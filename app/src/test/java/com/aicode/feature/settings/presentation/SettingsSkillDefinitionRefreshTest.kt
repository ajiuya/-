package com.aicode.feature.settings.presentation

import android.app.Application
import android.content.ContextWrapper
import com.aicode.feature.settings.data.local.CustomModelMetadataStore
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.model.modelMetadataKey
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import androidx.lifecycle.ViewModelStore
import com.aicode.core.util.FileLogger
import com.aicode.core.util.LogLevel
import com.aicode.feature.agent.data.local.dao.CallSummary
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerImageCatalogData
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.LocalContainerRuntime
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.container.RootfsSource
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.agent.domain.skill.Skill
import com.aicode.feature.agent.domain.skill.SkillDefinitionSourceChanged
import com.aicode.feature.agent.domain.skill.SkillEntry
import com.aicode.feature.agent.domain.skill.SkillRepository
import com.aicode.feature.agent.domain.skill.SkillRepository.DefinitionSnapshot
import com.aicode.feature.agent.domain.skill.SkillScope
import com.aicode.feature.agent.domain.subagent.AgentDefinition
import com.aicode.feature.agent.domain.subagent.AgentDefinitionEntry
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.agent.domain.subagent.AgentDefinitionScope
import com.aicode.feature.agent.domain.subagent.SubagentTierSelection
import com.aicode.feature.settings.data.repository.AppThemeMode
import com.aicode.feature.settings.data.repository.BackgroundSettingsRepository
import com.aicode.feature.settings.data.repository.ChatBubbleStyle
import com.aicode.feature.settings.data.repository.ContainerProfileSnapshot
import com.aicode.feature.settings.data.repository.ContainerSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionModeRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ProxyConfig
import com.aicode.feature.settings.data.repository.StartupSessionMode
import com.aicode.feature.settings.data.repository.ThemeSettingsRepository
import com.aicode.feature.settings.data.repository.UpdateChannel
import com.aicode.feature.terminal.data.repository.TerminalSettings
import com.aicode.feature.workspace.domain.WorkspaceExecutionContextFactory
import io.mockk.Runs
import io.mockk.clearMocks
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsSkillDefinitionRefreshTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val skillRepository = mockk<SkillRepository>()
    private val agentRepository = mockk<com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository>()
    private var agentSource = "fixture-subagents"
    private var agentSnapshot = com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository.DefinitionSnapshot(agentSource, emptyList(), emptySet())
    private val definitionFactory = mockk<WorkspaceExecutionContextFactory>()
    @get:Rule val metadataFiles = TemporaryFolder()
    private lateinit var metadataStore: CustomModelMetadataStore
    private val metadataService = mockk<ModelMetadataService>(relaxed = true)
    private val modelApi = mockk<com.aicode.feature.settings.data.remote.ModelApiService>(relaxed = true)
    private val metadataProviderFlow = MutableStateFlow<List<AIProviderConfig>>(emptyList())
    private val providerRepository = mockk<AIProviderRepository>(relaxed = true) {
        every { getAllProviders() } returns metadataProviderFlow
        coEvery { getProviderById(any()) } answers { metadataProviderFlow.value.firstOrNull { it.id == firstArg<String>() } }
    }
    private val skillChanges = MutableSharedFlow<Unit>()
    private val agentChanges = MutableSharedFlow<Unit>()
    private val connectionStates = MutableStateFlow(ConnectionState.DISCONNECTED)
    private val remoteIdentities = MutableStateFlow<RemoteConnectionIdentity?>(null)
    private val sftpChannelLimits = MutableStateFlow(GeneralSettingsRepository.DEFAULT_SFTP_CHANNEL_LIMIT)
    private val compactionEfforts = MutableStateFlow(ReasoningEffort.LOW)
    private val generalSettings = mockk<GeneralSettingsRepository>(relaxed = true) {
        every { typewriterCharsPerSecondFlow } returns MutableStateFlow(GeneralSettingsRepository.DEFAULT_TYPEWRITER_CHARS_PER_SECOND)
        every { autoExpandReasoningFlow } returns MutableStateFlow(false)
        every { sftpChannelLimitFlow } returns sftpChannelLimits
        every { autoRemoveStaleModelsFlow } returns MutableStateFlow(false)
        every { startupSessionModeFlow } returns MutableStateFlow(StartupSessionMode.NEW_SESSION)
        every { firstByteTimeoutSecFlow } returns MutableStateFlow(300)
        every { streamIdleTimeoutSecFlow } returns MutableStateFlow(300)
        every { maxNetworkRetriesFlow } returns MutableStateFlow(0)
        every { enterToSendFlow } returns MutableStateFlow(false)
        every { compactionThresholdPercentFlow } returns MutableStateFlow(85)
        every { compactionReasoningEffortFlow } returns compactionEfforts
        every { sendFileMaxSizeMbFlow } returns MutableStateFlow(100)
        every { goalMaxTurnsFlow } returns MutableStateFlow(50)
        every { goalMaxTokensFlow } returns MutableStateFlow(500_000)
        every { deleteExternalWorkspaceSessionsFlow } returns MutableStateFlow(false)
        every { promptsAnnouncementShownHashFlow } returns MutableStateFlow<String?>(null)
    }
    private val chrootProfile = ContainerProfile(
        id = "settings-chroot-fixture",
        name = "CHROOT fixture",
        rootfsSource = RootfsSource.Asset("fixture-rootfs.bin"),
        shellPath = "/bin/sh",
        isBuiltin = false,
        localRuntime = LocalContainerRuntime.CHROOT,
        chrootInstance = null
    )
    private val profiles = MutableStateFlow(listOf(chrootProfile))
    private val containerSettings = mockk<ContainerSettingsRepository>(relaxed = true) {
        every { activeProfileIdFlow } returns MutableStateFlow(chrootProfile.id)
        every { defaultContainerIdFlow } returns MutableStateFlow(chrootProfile.id)
        every { customProfilesFlow } returns profiles
        every { downloadedImagesFlow } returns MutableStateFlow(emptyList())
        every { announcementShownHashFlow } returns MutableStateFlow<String?>(null)
    }
    private val containerInstaller = mockk<ContainerInstaller>(relaxed = true)
    private val runtimeActions = mockk<com.aicode.feature.agent.domain.container.runtime.LocalRuntimeUserActions>(relaxed = true)
    private val executionModeRepository = mockk<ExecutionModeRepository>(relaxed = true)
    private val executionModeHolder = ExecutionModeHolder()
    private var currentSource = "host-definitions:fixture-a"
    private var nextSnapshot = DefinitionSnapshot(currentSource, emptyList(), emptySet())
    private var readSnapshot: suspend () -> DefinitionSnapshot = { nextSnapshot }
    private var readAgentSnapshot: suspend () -> AgentDefinitionRepository.DefinitionSnapshot = { agentSnapshot }
    private var snapshotReads = 0
    private var agentSnapshotReads = 0
    private var startupSnapshotReads = 0
    private lateinit var viewModel: SettingsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        metadataStore = CustomModelMetadataStore(object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getCacheDir(): File = metadataFiles.root
        })
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } just Runs
        every { skillRepository.sourceIdentity() } answers { currentSource }
        every { skillRepository.checkSourceIdentity(any()) } answers {
            if (firstArg<String>() != currentSource) throw SkillDefinitionSourceChanged()
        }
        coEvery { skillRepository.readDefinitionSnapshot(definitionFactory, forceRefresh = true) } coAnswers {
            snapshotReads++
            readSnapshot()
        }
        every { agentRepository.sourceIdentity() } answers { agentSource }
        every { agentRepository.checkSourceIdentity(any()) } answers {
            if (firstArg<String>() != agentSource) throw com.aicode.feature.agent.domain.subagent.AgentDefinitionSourceChanged()
        }
        coEvery { agentRepository.readDefinitionSnapshot(definitionFactory, forceRefresh = true) } coAnswers {
            agentSnapshotReads++
            readAgentSnapshot()
        }
        coEvery { definitionFactory.freeze(null, null, null) } throws
            AssertionError("Settings definition refresh must not freeze guest execution")
        viewModel = createViewModel()
        store.put("settings-skills", viewModel)
        settle()
        assertEquals(listOf(chrootProfile), viewModel.customProfiles.value)
        assertEquals(ExecutionMode.LOCAL_PROOT, viewModel.executionMode.value)
        startupSnapshotReads = snapshotReads
        clearMocks(
            definitionFactory,
            answers = false,
            recordedCalls = true,
            childMocks = false,
            verificationMarks = false,
            exclusionRules = false
        )
    }

    @After
    fun tearDown() {
        try {
            store.clear()
            settle()
        } finally {
            unmockkObject(FileLogger)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun invalidRemoteProfileDoesNotChangeSelectionExecutionModeOrHolder() {
        val invalid = chrootProfile.copy(
            id = "invalid-ssh", mode = ExecutionMode.REMOTE_SSH,
            localRuntime = LocalContainerRuntime.PROOT, rootfsSource = RootfsSource.LocalFile("content://fixture/local")
        )
        profiles.value = listOf(invalid, chrootProfile)
        settle()
        val holderRevision = executionModeHolder.modeSelectionRevision

        viewModel.setActiveContainerProfile(invalid.id)
        settle()

        coVerify(exactly = 0) { containerSettings.setActiveProfile(any()) }
        coVerify(exactly = 0) { executionModeRepository.setExecutionMode(any()) }
        assertEquals(ExecutionMode.LOCAL_PROOT, executionModeHolder.currentMode())
        assertEquals(holderRevision, executionModeHolder.modeSelectionRevision)
        assertEquals(chrootProfile.id, viewModel.activeProfileId.value)
    }

    @Test
    fun validRemoteProfileStillChangesSelectionAndExecutionMode() {
        val valid = chrootProfile.copy(
            id = "valid-ssh", mode = ExecutionMode.REMOTE_SSH,
            localRuntime = LocalContainerRuntime.PROOT, rootfsSource = RootfsSource.RemoteSsh("fixture", "/workspace")
        )
        profiles.value = listOf(valid, chrootProfile)
        settle()

        viewModel.setActiveContainerProfile(valid.id)
        settle()

        coVerify(exactly = 1) { containerSettings.setActiveProfile(valid.id) }
        coVerify(exactly = 1) { executionModeRepository.setExecutionMode(ExecutionMode.REMOTE_SSH) }
        assertEquals(ExecutionMode.REMOTE_SSH, executionModeHolder.currentMode())
    }

    @Test
    fun ordinaryDeletionUsesThePublishedFallbackEvenWhenTheUiSelectionFlowIsStillOld() {
        val removed = chrootProfile.copy(id = "removed-proot", localRuntime = LocalContainerRuntime.PROOT,
            rootfsSource = RootfsSource.LocalFile("content://fixture/removed"))
        val fallback = removed.copy(id = "remaining-ssh", mode = ExecutionMode.REMOTE_SSH,
            rootfsSource = RootfsSource.RemoteSsh("channel", "/remote"))
        val identity = Any()
        val before = ContainerProfileSnapshot(removed.id, removed.id, listOf(removed, fallback), 7L, 9L, identity)
        val after = ContainerProfileSnapshot(fallback.id, ContainerProfile.BUILTIN_ID, listOf(fallback), 8L, 10L, identity)
        coEvery { containerSettings.captureProfileSnapshot() } returnsMany listOf(before, after)
        assertEquals(chrootProfile.id, viewModel.activeProfileId.value)

        viewModel.deleteContainerProfile(removed)
        settle()

        coVerify(exactly = 1) { containerSettings.deleteCustomProfile(removed.id) }
        coVerify(exactly = 0) { containerSettings.setActiveProfile(any()) }
        coVerify(exactly = 0) { containerSettings.setDefaultContainerId(any()) }
        coVerify(exactly = 1) { executionModeRepository.setExecutionMode(ExecutionMode.REMOTE_SSH) }
        assertEquals(ExecutionMode.REMOTE_SSH, executionModeHolder.currentMode())
        coVerify(exactly = 1) { containerInstaller.deleteCustomRootfs(removed, any()) }
    }

    @Test
    fun aNewerSelectionAfterOrdinaryDeletionIsNotReplacedByTheOldFallback() {
        val removed = chrootProfile.copy(id = "removed-proot", localRuntime = LocalContainerRuntime.PROOT)
        val next = removed.copy(id = "next")
        val identity = Any()
        val before = ContainerProfileSnapshot(removed.id, removed.id, listOf(removed, next), 7L, 9L, identity)
        val after = ContainerProfileSnapshot(next.id, next.id, listOf(next), 10L, 10L, identity)
        coEvery { containerSettings.captureProfileSnapshot() } returnsMany listOf(before, after)

        viewModel.deleteContainerProfile(removed)
        settle()

        coVerify(exactly = 1) { containerSettings.deleteCustomProfile(removed.id) }
        coVerify(exactly = 0) { executionModeRepository.setExecutionMode(any()) }
        coVerify(exactly = 0) { containerSettings.setActiveProfile(any()) }
        assertEquals(ExecutionMode.LOCAL_PROOT, executionModeHolder.currentMode())
        coVerify(exactly = 1) { containerInstaller.deleteCustomRootfs(removed, any()) }
    }

    @Test
    fun deletingTheLastOrdinaryProfileDoesNotRestoreTheUserListOrRewriteTheDefaultInTheViewModel() {
        val removed = chrootProfile.copy(id = "last-proot", localRuntime = LocalContainerRuntime.PROOT)
        val identity = Any()
        val before = ContainerProfileSnapshot(removed.id, removed.id, listOf(removed), 7L, 9L, identity)
        val after = ContainerProfileSnapshot(ContainerProfile.BUILTIN_ID, ContainerProfile.BUILTIN_ID, emptyList(), 8L, 10L, identity)
        coEvery { containerSettings.captureProfileSnapshot() } returnsMany listOf(before, after)

        viewModel.deleteContainerProfile(removed)
        settle()

        coVerify(exactly = 1) { containerSettings.deleteCustomProfile(removed.id) }
        coVerify(exactly = 0) { containerSettings.upsertCustomProfile(any(), any()) }
        coVerify(exactly = 0) { containerSettings.setDefaultContainerId(any()) }
        coVerify(exactly = 1) { executionModeRepository.setExecutionMode(ExecutionMode.LOCAL_PROOT) }
        assertTrue(after.profiles.isEmpty())
    }

    @Test
    fun uriEditPublishesTheExpectedSnapshotInsideTheCleanupBoundary() {
        val old = chrootProfile.copy(localRuntime = LocalContainerRuntime.PROOT, rootfsSource = RootfsSource.LocalFile("content://fixture/old"))
        val edited = old.copy(rootfsSource = RootfsSource.LocalFile("content://fixture/new"))
        val snapshot = ContainerProfileSnapshot(old.id, old.id, listOf(old), 7, 9, Any())
        coEvery { containerSettings.captureProfileSnapshot() } returns snapshot
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var finished = false
        coEvery { containerInstaller.replaceCustomRootfs(any(), any(), any(), any()) } coAnswers {
            assertEquals(old, firstArg<ContainerProfile>())
            secondArg<() -> Unit>()()
            entered.complete(Unit)
            release.await()
            secondArg<() -> Unit>()()
            arg<suspend () -> Unit>(3)()
            coVerify(exactly = 1) { containerSettings.upsertCustomProfile(edited, snapshot) }
            finished = true
        }

        viewModel.editCustomContainerProfile(edited, setAsDefault = false)
        settle()
        assertTrue(entered.isCompleted)
        coVerify(exactly = 0) { containerSettings.upsertCustomProfile(any(), any()) }
        coVerify(exactly = 0) { containerSettings.setDefaultContainerId(any()) }
        assertFalse(finished)
        release.complete(Unit)
        settle()

        assertTrue(finished)
        coVerify(exactly = 1) { containerSettings.setDefaultContainerId(ContainerProfile.BUILTIN_ID) }
        coVerify(exactly = 0) { containerInstaller.deleteCustomRootfs(any(), any()) }
    }

    @Test
    fun assetChangesAndLocalFileToAssetUseTheSameAtomicCleanupPublication() {
        val newSource = RootfsSource.Asset("replacement-fixture.bin")
        for (oldSource in listOf(RootfsSource.Asset("old-fixture.bin"), RootfsSource.LocalFile("content://fixture/old"))) {
            val old = chrootProfile.copy(localRuntime = LocalContainerRuntime.PROOT, rootfsSource = oldSource)
            val edited = old.copy(rootfsSource = newSource)
            val snapshot = ContainerProfileSnapshot(old.id, ContainerProfile.BUILTIN_ID, listOf(old), 7, 9, Any())
            coEvery { containerSettings.captureProfileSnapshot() } returns snapshot
            var publishedInsideCleanup = false
            coEvery { containerInstaller.replaceCustomRootfs(old, any(), any(), any()) } coAnswers {
                secondArg<() -> Unit>()()
                coVerify(exactly = 0) { containerSettings.upsertCustomProfile(edited, snapshot) }
                arg<suspend () -> Unit>(3)()
                coVerify(exactly = 1) { containerSettings.upsertCustomProfile(edited, snapshot) }
                publishedInsideCleanup = true
            }

            viewModel.editCustomContainerProfile(edited, setAsDefault = false)
            settle()

            assertTrue(publishedInsideCleanup)
            coVerify(exactly = 1) { containerInstaller.replaceCustomRootfs(old, any(), any(), any()) }
            coVerify(exactly = 0) { containerInstaller.deleteCustomRootfs(any(), any()) }
        }
    }

    @Test
    fun revokedPhoneGrantAtPublicationReportsFailureAndDoesNotChangeTheDefault() {
        val old = chrootProfile
        every { runtimeActions.state(old) } returns com.aicode.feature.agent.domain.container.runtime.LocalRuntimeState(
            old.chrootInstance, rootEnabled = true, journalHealthy = true, recoveryRequired = false,
            activeLaunches = 0, authorizedOwners = 0, busy = false)
        val edited = old.copy(chrootHostDirectories = listOf(com.aicode.feature.agent.domain.container.ChrootHostDirectory(
            "content://com.android.externalstorage.documents/tree/primary%3ANotes", "/storage/emulated/0/Notes", 8L, 9L)))
        val snapshot = ContainerProfileSnapshot(old.id, ContainerProfile.BUILTIN_ID, listOf(old), 7, 9, Any())
        coEvery { containerSettings.captureProfileSnapshot() } returns snapshot
        coEvery { containerSettings.upsertCustomProfile(edited, snapshot) } throws java.io.IOException("permission revoked")
        var failure: Int? = null
        viewModel.editCustomContainerProfile(edited, setAsDefault = true) { failure = it }
        settle()
        assertEquals(com.aicode.R.string.container_chroot_host_save_failed, failure)
        coVerify(exactly = 0) { containerSettings.setDefaultContainerId(any()) }
    }

    @Test
    fun editCancelledWhileQueuedForCleanupCannotPublishOrChangeTheDefault() {
        val old = chrootProfile.copy(localRuntime = LocalContainerRuntime.PROOT, rootfsSource = RootfsSource.LocalFile("content://fixture/old"))
        val edited = old.copy(rootfsSource = RootfsSource.LocalFile("content://fixture/new"))
        val snapshot = ContainerProfileSnapshot(old.id, old.id, listOf(old), 7, 9, Any())
        coEvery { containerSettings.captureProfileSnapshot() } returns snapshot
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { containerInstaller.replaceCustomRootfs(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            secondArg<() -> Unit>()()
            arg<suspend () -> Unit>(3)()
        }
        viewModel.editCustomContainerProfile(edited, setAsDefault = true)
        settle()
        assertTrue(entered.isCompleted)
        every { containerSettings.checkProfileSnapshot(snapshot) } throws CancellationException("Fixture changed while waiting")
        release.complete(Unit)
        settle()

        coVerify(exactly = 0) { containerSettings.upsertCustomProfile(any(), any()) }
        coVerify(exactly = 0) { containerSettings.setDefaultContainerId(any()) }
    }

    @Test
    fun subagentRefreshIncludesDisabledRolesWithoutFreezingUncreatedChroot() {
        val role = com.aicode.feature.agent.domain.subagent.AgentDefinition(name = "编码员", description = "code", prompt = "body")
        agentSnapshot = agentSnapshot.copy(entries = listOf(com.aicode.feature.agent.domain.subagent.AgentDefinitionEntry(
            role, com.aicode.feature.agent.domain.subagent.AgentDefinitionScope.GLOBAL)), disabledNames = setOf("编码员"))
        viewModel.refreshSubAgents()
        settle()
        assertEquals("编码员", viewModel.subAgents.value.single().name)
        assertTrue(viewModel.subAgents.value.single().disabled)
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun subagentSourceChangeCannotPublishAStaleSnapshot() {
        val role = com.aicode.feature.agent.domain.subagent.AgentDefinition(name = "旧角色", description = "", prompt = "body")
        agentSnapshot = agentSnapshot.copy(entries = listOf(com.aicode.feature.agent.domain.subagent.AgentDefinitionEntry(
            role, com.aicode.feature.agent.domain.subagent.AgentDefinitionScope.GLOBAL)))
        viewModel.refreshSubAgents()
        settle()
        assertEquals("旧角色", viewModel.subAgents.value.single().name)
        agentSource = "another-workspace"
        viewModel.refreshSubAgents()
        settle()
        assertTrue(viewModel.subAgents.value.isEmpty())
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun explicitSkillRefreshDoesNotFreezeGuestExecution() {
        val global = entry("MiXeD", SkillScope.GLOBAL, listOf("readFile", "search"))
        val project = entry("ProjectSkill", SkillScope.PROJECT)
        val plugin = entry("PluginSkill", SkillScope.PLUGIN)
        nextSnapshot = DefinitionSnapshot(
            currentSource,
            listOf(global, project, plugin),
            setOf("mixed", "missing-skill")
        )

        viewModel.refreshSkills()
        settle()

        assertTrue(chrootProfile.isChroot)
        assertNull(chrootProfile.chrootInstance)
        assertEquals(
            listOf(
                uiEntry("MiXeD", SkillScope.GLOBAL, disabled = true, requiredTools = listOf("readFile", "search")),
                uiEntry("ProjectSkill", SkillScope.PROJECT),
                uiEntry("PluginSkill", SkillScope.PLUGIN)
            ),
            viewModel.skills.value
        )
        coVerify(exactly = startupSnapshotReads + 1) {
            skillRepository.readDefinitionSnapshot(definitionFactory, forceRefresh = true)
        }
        verify(exactly = 0) { skillRepository.disabledNames() }
        verify(exactly = 0) { skillRepository.listAllSkills() }
        verify(exactly = 0) { skillRepository.listAllSkills(any()) }
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun setSkillEnabledWritesThenRefreshesTheSameSource() = runTest(dispatcher) {
        publish(entry("ProjectSkill", SkillScope.PROJECT))
        val readsBeforeWrite = snapshotReads
        val writeEntered = CompletableDeferred<Triple<String, Boolean, SkillScope>>()
        val finishWrite = CompletableDeferred<Unit>()
        val writeSource = CompletableDeferred<String>()
        val refreshed = CompletableDeferred<DefinitionSnapshot>()
        every { skillRepository.setSkillDisabled(any(), any(), any()) } answers {
            writeEntered.complete(Triple(firstArg(), secondArg(), thirdArg()))
            runBlocking { finishWrite.await() }
            nextSnapshot = nextSnapshot.copy(disabledNames = setOf("projectskill"))
            writeSource.complete(currentSource)
        }
        readSnapshot = { nextSnapshot.also { refreshed.complete(it) } }

        try {
            viewModel.setSkillEnabled("ProjectSkill", enabled = false, scope = SkillScope.PROJECT)
            runCurrent()
            assertEquals(Triple("ProjectSkill", true, SkillScope.PROJECT), writeEntered.await())
            assertEquals(readsBeforeWrite, snapshotReads)
            assertEquals(listOf(uiEntry("ProjectSkill", SkillScope.PROJECT)), viewModel.skills.value)

            finishWrite.complete(Unit)
            val sourceUsedForWrite = writeSource.await()
            val snapshotUsedForRefresh = refreshed.await()
            runCurrent()

            assertEquals(sourceUsedForWrite, snapshotUsedForRefresh.sourceIdentity)
            assertEquals(setOf("projectskill"), snapshotUsedForRefresh.disabledNames)
            assertEquals(readsBeforeWrite + 1, snapshotReads)
            assertEquals(
                listOf(uiEntry("ProjectSkill", SkillScope.PROJECT, disabled = true)),
                viewModel.skills.value
            )
            verify(exactly = 1) {
                skillRepository.setSkillDisabled("ProjectSkill", true, SkillScope.PROJECT)
            }
            assertNoGuestFreezeForExplicitSkillOperations()
        } finally {
            finishWrite.complete(Unit)
        }
    }

    @Test
    fun olderConcurrentRefreshCannotOverwriteNewerSnapshot() {
        val oldResult = CompletableDeferred<DefinitionSnapshot>()
        val newResult = CompletableDeferred<DefinitionSnapshot>()
        val oldEntered = CompletableDeferred<Unit>()
        val newEntered = CompletableDeferred<Unit>()
        val oldReturned = CompletableDeferred<Unit>()
        var request = 0
        readSnapshot = {
            when (++request) {
                1 -> {
                    oldEntered.complete(Unit)
                    oldResult.await().also { oldReturned.complete(Unit) }
                }
                2 -> {
                    newEntered.complete(Unit)
                    newResult.await()
                }
                else -> error("Unexpected fixture snapshot request")
            }
        }

        viewModel.refreshSkills()
        settle()
        assertTrue(oldEntered.isCompleted)
        viewModel.refreshSkills()
        settle()
        assertTrue(newEntered.isCompleted)

        newResult.complete(snapshot(entry("NewSkill", SkillScope.PROJECT)))
        settle()
        assertEquals(listOf(uiEntry("NewSkill", SkillScope.PROJECT)), viewModel.skills.value)
        assertFalse(oldReturned.isCompleted)

        oldResult.complete(snapshot(entry("OldSkill", SkillScope.GLOBAL)))
        settle()
        assertTrue(oldReturned.isCompleted)
        assertEquals(listOf(uiEntry("NewSkill", SkillScope.PROJECT)), viewModel.skills.value)
        assertEquals(startupSnapshotReads + 2, snapshotReads)
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun sourceChangeDuringReadClearsOldSkillsAndAllowsRefreshFromTheNewSource() {
        publish(entry("OldSkill", SkillScope.GLOBAL))
        val entered = CompletableDeferred<Unit>()
        val sourceChanged = CompletableDeferred<Unit>()
        readSnapshot = {
            entered.complete(Unit)
            sourceChanged.await()
            throw SkillDefinitionSourceChanged()
        }
        viewModel.refreshSkills()
        settle()
        assertTrue(entered.isCompleted)
        assertEquals(listOf(uiEntry("OldSkill", SkillScope.GLOBAL)), viewModel.skills.value)

        currentSource = "host-definitions:fixture-b"
        sourceChanged.complete(Unit)
        settle()
        assertTrue(viewModel.skills.value.isEmpty())
        verify(exactly = 0) { FileLogger.w("SettingsViewModel", "刷新技能失败", any()) }

        nextSnapshot = snapshot(entry("NewSkill", SkillScope.PROJECT))
        readSnapshot = { nextSnapshot }
        viewModel.refreshSkills()
        settle()
        assertEquals(listOf(uiEntry("NewSkill", SkillScope.PROJECT)), viewModel.skills.value)
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun sourceChangeImmediatelyBeforePublishRejectsTheStaleSnapshot() {
        publish(entry("OldSkill", SkillScope.GLOBAL))
        val stale = snapshot(entry("LateSkill", SkillScope.PROJECT))
        readSnapshot = {
            currentSource = "host-definitions:fixture-b"
            stale
        }

        viewModel.refreshSkills()
        settle()

        assertTrue(viewModel.skills.value.isEmpty())
        verify { skillRepository.checkSourceIdentity(stale.sourceIdentity) }
        verify(exactly = 0) { FileLogger.w("SettingsViewModel", "刷新技能失败", any()) }
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun genuineCancellationCancelsRefreshWithoutClearingPublishedSkills() {
        publish(entry("ExistingSkill", SkillScope.PROJECT))
        val cancellation = CancellationException("fixture-real-cancellation")
        val completion = CompletableDeferred<Throwable?>()
        lateinit var refreshJob: Job
        readSnapshot = {
            refreshJob = currentCoroutineContext().job
            refreshJob.invokeOnCompletion { completion.complete(it) }
            throw cancellation
        }

        viewModel.refreshSkills()
        settle()

        assertTrue(refreshJob.isCancelled)
        assertTrue(completion.isCompleted)
        assertSame(cancellation, completion.getCompleted())
        assertEquals(listOf(uiEntry("ExistingSkill", SkillScope.PROJECT)), viewModel.skills.value)
        verify(exactly = 0) { FileLogger.w("SettingsViewModel", "刷新技能失败", any()) }

        nextSnapshot = snapshot(entry("RecoveredSkill", SkillScope.PROJECT))
        readSnapshot = { nextSnapshot }
        viewModel.refreshSkills()
        settle()
        assertEquals(listOf(uiEntry("RecoveredSkill", SkillScope.PROJECT)), viewModel.skills.value)
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun clearingViewModelStoreCancelsAnInFlightSnapshotRead() {
        publish(entry("ExistingSkill", SkillScope.GLOBAL))
        val entered = CompletableDeferred<Unit>()
        val readFinished = CompletableDeferred<Unit>()
        val completion = CompletableDeferred<Throwable?>()
        lateinit var refreshJob: Job
        readSnapshot = {
            refreshJob = currentCoroutineContext().job
            refreshJob.invokeOnCompletion { completion.complete(it) }
            entered.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                readFinished.complete(Unit)
            }
        }
        viewModel.refreshSkills()
        settle()
        assertTrue(entered.isCompleted)
        assertFalse(readFinished.isCompleted)

        store.clear()
        settle()

        assertTrue(refreshJob.isCancelled)
        assertTrue(readFinished.isCompleted)
        assertTrue(completion.isCompleted)
        assertTrue(completion.getCompleted() is CancellationException)
        assertEquals(listOf(uiEntry("ExistingSkill", SkillScope.GLOBAL)), viewModel.skills.value)
        verify(exactly = 0) { FileLogger.w("SettingsViewModel", "刷新技能失败", any()) }
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun ordinaryReadFailureIsLoggedRatherThanReportedAsAnEmptySuccess() {
        publish(entry("ExistingSkill", SkillScope.GLOBAL))
        val failure = IOException("fixture-snapshot-read-failure")
        readSnapshot = { throw failure }

        viewModel.refreshSkills()
        settle()

        assertTrue(viewModel.skills.value.isEmpty())
        verify(exactly = 1) { FileLogger.w("SettingsViewModel", "刷新技能失败", failure) }
        nextSnapshot = snapshot(entry("RecoveredSkill", SkillScope.PROJECT))
        readSnapshot = { nextSnapshot }
        viewModel.refreshSkills()
        settle()
        assertEquals(listOf(uiEntry("RecoveredSkill", SkillScope.PROJECT)), viewModel.skills.value)
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun remoteUnavailableStatesClearBothPublishedListsWithoutStartingNewReads() {
        for (state in listOf(ConnectionState.DISCONNECTED, ConnectionState.CONNECTING, ConnectionState.FAILED)) {
            connectRemoteDefinitions()
            val readsBeforeDisconnect = snapshotReads to agentSnapshotReads

            connectionStates.value = state
            settle()

            assertTrue(viewModel.skills.value.isEmpty())
            assertTrue(viewModel.subAgents.value.isEmpty())
            assertEquals(readsBeforeDisconnect, snapshotReads to agentSnapshotReads)
        }
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun remoteDisconnectCancelsEveryInFlightSkillAndSubagentRefresh() {
        connectRemoteDefinitions()
        val jobs = mutableListOf<Job>()
        var finished = 0
        readSnapshot = {
            jobs += currentCoroutineContext().job
            try {
                awaitCancellation()
            } finally {
                finished++
            }
        }
        readAgentSnapshot = {
            jobs += currentCoroutineContext().job
            try {
                awaitCancellation()
            } finally {
                finished++
            }
        }
        repeat(2) {
            viewModel.refreshSkills()
            viewModel.refreshSubAgents()
            settle()
        }
        assertEquals(4, jobs.size)
        assertTrue(jobs.all { it.isActive })
        assertEquals(listOf("RemoteSkill"), viewModel.skills.value.map { it.name })
        assertEquals(listOf("RemoteRole"), viewModel.subAgents.value.map { it.name })

        connectionStates.value = ConnectionState.DISCONNECTED
        settle()

        assertTrue(jobs.all { it.isCancelled && it.isCompleted })
        assertEquals(4, finished)
        assertTrue(viewModel.skills.value.isEmpty())
        assertTrue(viewModel.subAgents.value.isEmpty())
        verify(exactly = 0) { FileLogger.w("SettingsViewModel", "刷新技能失败", any()) }
        verify(exactly = 0) { FileLogger.w("SettingsViewModel", "刷新子代理失败", any()) }
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun disconnectedManualAndFileRefreshesAreRejected() = runTest(dispatcher.scheduler) {
        connectRemoteDefinitions()
        val readsBeforeDisconnect = snapshotReads to agentSnapshotReads
        connectionStates.value = ConnectionState.DISCONNECTED

        viewModel.refreshSkills()
        viewModel.refreshSubAgents()

        assertTrue(viewModel.skills.value.isEmpty())
        assertTrue(viewModel.subAgents.value.isEmpty())
        runCurrent()
        for (state in listOf(ConnectionState.DISCONNECTED, ConnectionState.CONNECTING, ConnectionState.FAILED)) {
            connectionStates.value = state
            runCurrent()
            viewModel.refreshSkills()
            viewModel.refreshSubAgents()
            skillChanges.emit(Unit)
            agentChanges.emit(Unit)
            runCurrent()
            assertEquals(readsBeforeDisconnect, snapshotReads to agentSnapshotReads)
            assertTrue(viewModel.skills.value.isEmpty())
            assertTrue(viewModel.subAgents.value.isEmpty())
        }
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun disconnectBeforeQueuedManualRefreshPreventsBothRepositoryReads() {
        connectRemoteDefinitions()
        val readsBeforeQueue = snapshotReads to agentSnapshotReads

        viewModel.refreshSkills()
        viewModel.refreshSubAgents()
        connectionStates.value = ConnectionState.FAILED
        settle()

        assertEquals(readsBeforeQueue, snapshotReads to agentSnapshotReads)
        assertTrue(viewModel.skills.value.isEmpty())
        assertTrue(viewModel.subAgents.value.isEmpty())
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun disconnectImmediatelyBeforePublicationRejectsSkillsAndSubagents() {
        for (refreshSkills in listOf(true, false)) {
            connectRemoteDefinitions()
            if (refreshSkills) {
                readSnapshot = {
                    connectionStates.value = ConnectionState.DISCONNECTED
                    snapshot(entry("LateSkill", SkillScope.PROJECT))
                }
                viewModel.refreshSkills()
            } else {
                readAgentSnapshot = {
                    connectionStates.value = ConnectionState.DISCONNECTED
                    roleSnapshot("LateRole")
                }
                viewModel.refreshSubAgents()
            }
            settle()

            assertTrue(viewModel.skills.value.isEmpty())
            assertTrue(viewModel.subAgents.value.isEmpty())
        }
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun lateRemoteReadsCannotRepopulateEitherListAfterDisconnect() {
        connectRemoteDefinitions()
        val lateSkill = snapshot(entry("LateSkill", SkillScope.GLOBAL))
        val lateRole = roleSnapshot("LateRole")
        val release = CompletableDeferred<Unit>()
        val jobs = mutableListOf<Job>()
        var returned = 0
        readSnapshot = {
            jobs += currentCoroutineContext().job
            withContext(NonCancellable) {
                release.await()
                returned++
                lateSkill
            }
        }
        readAgentSnapshot = {
            jobs += currentCoroutineContext().job
            withContext(NonCancellable) {
                release.await()
                returned++
                lateRole
            }
        }
        try {
            viewModel.refreshSkills()
            viewModel.refreshSubAgents()
            settle()
            assertEquals(2, jobs.size)
            connectionStates.value = ConnectionState.DISCONNECTED
            settle()
            assertTrue(jobs.all { it.isCancelled && !it.isCompleted })
            assertTrue(viewModel.skills.value.isEmpty())
            assertTrue(viewModel.subAgents.value.isEmpty())

            release.complete(Unit)
            settle()

            assertEquals(2, returned)
            assertTrue(jobs.all { it.isCompleted })
            assertTrue(viewModel.skills.value.isEmpty())
            assertTrue(viewModel.subAgents.value.isEmpty())
            assertNoGuestFreezeForExplicitSkillOperations()
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun reconnectPublishesNewSourceBeforeCancelledOldReadsFinish() {
        connectRemoteDefinitions()
        val lateSkill = snapshot(entry("LateSkill", SkillScope.GLOBAL))
        val lateRole = roleSnapshot("LateRole")
        val release = CompletableDeferred<Unit>()
        var returned = 0
        readSnapshot = {
            withContext(NonCancellable) {
                release.await()
                returned++
                lateSkill
            }
        }
        readAgentSnapshot = {
            withContext(NonCancellable) {
                release.await()
                returned++
                lateRole
            }
        }
        try {
            viewModel.refreshSkills()
            viewModel.refreshSubAgents()
            settle()
            connectionStates.value = ConnectionState.DISCONNECTED
            settle()
            assertTrue(viewModel.skills.value.isEmpty())
            assertTrue(viewModel.subAgents.value.isEmpty())
            val readsBeforeReconnect = snapshotReads to agentSnapshotReads

            connectRemoteDefinitions("fixture-reconnected", "ReconnectedSkill", "ReconnectedRole")

            assertEquals(readsBeforeReconnect.first + 1, snapshotReads)
            assertEquals(readsBeforeReconnect.second + 1, agentSnapshotReads)
            assertEquals(0, returned)
            verify { skillRepository.checkSourceIdentity(currentSource) }
            verify { agentRepository.checkSourceIdentity(agentSource) }
            release.complete(Unit)
            settle()
            assertEquals(2, returned)
            assertEquals(listOf("ReconnectedSkill"), viewModel.skills.value.map { it.name })
            assertEquals(listOf("ReconnectedRole"), viewModel.subAgents.value.map { it.name })
            assertNoGuestFreezeForExplicitSkillOperations()
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun connectedIdentityReplacementRefreshesBothListsAndRejectsLateReads() {
        connectRemoteDefinitions()
        val oldIdentity = remoteIdentities.value
        val lateSkill = snapshot(entry("LateSkill", SkillScope.GLOBAL))
        val lateRole = roleSnapshot("LateRole")
        val release = CompletableDeferred<Unit>()
        val jobs = mutableListOf<Job>()
        var returned = 0
        readSnapshot = {
            jobs += currentCoroutineContext().job
            withContext(NonCancellable) {
                release.await()
                returned++
                lateSkill
            }
        }
        readAgentSnapshot = {
            jobs += currentCoroutineContext().job
            withContext(NonCancellable) {
                release.await()
                returned++
                lateRole
            }
        }
        try {
            viewModel.refreshSkills()
            viewModel.refreshSubAgents()
            settle()
            assertEquals(2, jobs.size)
            val readsBeforeReplacement = snapshotReads to agentSnapshotReads
            assertEquals(ConnectionState.CONNECTED, connectionStates.value)

            connectRemoteDefinitions("fixture-b", "IdentitySkill", "IdentityRole")

            assertEquals(ConnectionState.CONNECTED, connectionStates.value)
            assertFalse(oldIdentity === remoteIdentities.value)
            assertEquals(readsBeforeReplacement.first + 1, snapshotReads)
            assertEquals(readsBeforeReplacement.second + 1, agentSnapshotReads)
            assertTrue(jobs.all { it.isCancelled && !it.isCompleted })
            assertEquals(0, returned)
            release.complete(Unit)
            settle()
            assertEquals(2, returned)
            assertTrue(jobs.all { it.isCompleted })
            assertEquals(listOf("IdentitySkill"), viewModel.skills.value.map { it.name })
            assertEquals(listOf("IdentityRole"), viewModel.subAgents.value.map { it.name })
            verify { skillRepository.checkSourceIdentity(currentSource) }
            verify { agentRepository.checkSourceIdentity(agentSource) }
            assertNoGuestFreezeForExplicitSkillOperations()
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun identityAbaReloadsNewGenerationWhenConnectionStateChangesAreConflated() {
        connectRemoteDefinitions("endpoint-a", "A1Skill", "A1Role")
        val firstIdentity = requireNotNull(remoteIdentities.value)
        val firstSkillSource = currentSource
        val firstRoleSource = agentSource
        val lateSkill = snapshot(entry("LateA1Skill", SkillScope.GLOBAL))
        val lateRole = roleSnapshot("LateA1Role")
        val release = CompletableDeferred<Unit>()
        val jobs = mutableListOf<Job>()
        var returned = 0
        readSnapshot = {
            jobs += currentCoroutineContext().job
            withContext(NonCancellable) {
                release.await()
                returned++
                lateSkill
            }
        }
        readAgentSnapshot = {
            jobs += currentCoroutineContext().job
            withContext(NonCancellable) {
                release.await()
                returned++
                lateRole
            }
        }
        try {
            viewModel.refreshSkills()
            viewModel.refreshSubAgents()
            settle()
            assertEquals(2, jobs.size)
            val readsBeforeReconnect = snapshotReads to agentSnapshotReads

            connectionStates.value = ConnectionState.DISCONNECTED
            connectRemoteDefinitions("endpoint-b", "BSkill", "BRole")
            val middleIdentity = remoteIdentities.value
            assertTrue(jobs.all { it.isCancelled && !it.isCompleted })
            connectionStates.value = ConnectionState.DISCONNECTED
            connectRemoteDefinitions("endpoint-a", "A2Skill", "A2Role")

            val finalIdentity = requireNotNull(remoteIdentities.value)
            assertEquals(ConnectionState.CONNECTED, connectionStates.value)
            assertFalse(firstIdentity === middleIdentity)
            assertFalse(firstIdentity === finalIdentity)
            assertFalse(firstIdentity.generation == finalIdentity.generation)
            assertFalse(firstSkillSource == currentSource)
            assertFalse(firstRoleSource == agentSource)
            assertEquals(readsBeforeReconnect.first + 2, snapshotReads)
            assertEquals(readsBeforeReconnect.second + 2, agentSnapshotReads)
            assertEquals(0, returned)
            release.complete(Unit)
            settle()
            assertEquals(2, returned)
            assertTrue(jobs.all { it.isCompleted })
            assertEquals(listOf("A2Skill"), viewModel.skills.value.map { it.name })
            assertEquals(listOf("A2Role"), viewModel.subAgents.value.map { it.name })
            verify { skillRepository.checkSourceIdentity(currentSource) }
            verify { agentRepository.checkSourceIdentity(agentSource) }
            assertNoGuestFreezeForExplicitSkillOperations()
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun connectedFileChangesReloadBothListsFromTheCurrentSource() = runTest(dispatcher.scheduler) {
        connectRemoteDefinitions()
        val readsBeforeChange = snapshotReads to agentSnapshotReads
        currentSource = "remote-definitions:profile-b"
        agentSource = "remote-subagents:profile-b"
        nextSnapshot = snapshot(entry("ChangedSkill", SkillScope.PROJECT))
        agentSnapshot = roleSnapshot("ChangedRole")

        skillChanges.emit(Unit)
        agentChanges.emit(Unit)
        runCurrent()

        assertEquals(readsBeforeChange.first + 1, snapshotReads)
        assertEquals(readsBeforeChange.second + 1, agentSnapshotReads)
        assertEquals(listOf("ChangedSkill"), viewModel.skills.value.map { it.name })
        assertEquals(listOf("ChangedRole"), viewModel.subAgents.value.map { it.name })
        verify { skillRepository.checkSourceIdentity(currentSource) }
        verify { agentRepository.checkSourceIdentity(agentSource) }
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun localSshStateChangesNeitherRefreshNorCancelLocalDefinitionReads() {
        publish(entry("LocalSkill", SkillScope.PROJECT))
        agentSnapshot = roleSnapshot("LocalRole")
        viewModel.refreshSubAgents()
        settle()
        val pendingSkill = CompletableDeferred<DefinitionSnapshot>()
        val pendingRole = CompletableDeferred<AgentDefinitionRepository.DefinitionSnapshot>()
        val jobs = mutableListOf<Job>()
        readSnapshot = {
            jobs += currentCoroutineContext().job
            pendingSkill.await()
        }
        readAgentSnapshot = {
            jobs += currentCoroutineContext().job
            pendingRole.await()
        }
        viewModel.refreshSkills()
        viewModel.refreshSubAgents()
        settle()
        assertEquals(2, jobs.size)
        val readsBeforeStateChanges = snapshotReads to agentSnapshotReads

        for (state in ConnectionState.entries) {
            connectionStates.value = state
            remoteIdentities.value = RemoteConnectionIdentity(mockk(), "/home/fixture")
            settle()
            assertTrue(jobs.all { it.isActive })
            assertEquals(readsBeforeStateChanges, snapshotReads to agentSnapshotReads)
            assertEquals(listOf("LocalSkill"), viewModel.skills.value.map { it.name })
            assertEquals(listOf("LocalRole"), viewModel.subAgents.value.map { it.name })
        }
        pendingSkill.complete(snapshot(entry("UpdatedLocalSkill", SkillScope.PROJECT)))
        pendingRole.complete(roleSnapshot("UpdatedLocalRole"))
        settle()
        assertEquals(listOf("UpdatedLocalSkill"), viewModel.skills.value.map { it.name })
        assertEquals(listOf("UpdatedLocalRole"), viewModel.subAgents.value.map { it.name })
        assertTrue(chrootProfile.isChroot)
        assertNull(chrootProfile.chrootInstance)
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun switchingFromRemoteToLocalCancelsReadsAndLoadsUncreatedChrootDefinitions() {
        connectRemoteDefinitions()
        val jobs = mutableListOf<Job>()
        readSnapshot = {
            jobs += currentCoroutineContext().job
            awaitCancellation()
        }
        readAgentSnapshot = {
            jobs += currentCoroutineContext().job
            awaitCancellation()
        }
        viewModel.refreshSkills()
        viewModel.refreshSubAgents()
        settle()
        assertEquals(2, jobs.size)
        currentSource = "host-definitions:after-remote"
        agentSource = "host-subagents:after-remote"
        nextSnapshot = snapshot(entry("LocalSkill", SkillScope.GLOBAL))
        agentSnapshot = roleSnapshot("LocalRole")
        readSnapshot = { nextSnapshot }
        readAgentSnapshot = { agentSnapshot }

        executionModeHolder.setMode(ExecutionMode.LOCAL_PROOT)
        connectionStates.value = ConnectionState.DISCONNECTED
        settle()

        assertTrue(jobs.all { it.isCancelled && it.isCompleted })
        assertEquals(listOf("LocalSkill"), viewModel.skills.value.map { it.name })
        assertEquals(listOf("LocalRole"), viewModel.subAgents.value.map { it.name })
        assertTrue(chrootProfile.isChroot)
        assertNull(chrootProfile.chrootInstance)
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun olderConcurrentSubagentRefreshCannotOverwriteNewerSnapshot() {
        val oldResult = CompletableDeferred<AgentDefinitionRepository.DefinitionSnapshot>()
        val newResult = CompletableDeferred<AgentDefinitionRepository.DefinitionSnapshot>()
        val oldReturned = CompletableDeferred<Unit>()
        var request = 0
        readAgentSnapshot = {
            when (++request) {
                1 -> oldResult.await().also { oldReturned.complete(Unit) }
                2 -> newResult.await()
                else -> error("Unexpected fixture subagent request")
            }
        }
        viewModel.refreshSubAgents()
        settle()
        viewModel.refreshSubAgents()
        settle()
        assertEquals(2, request)

        newResult.complete(roleSnapshot("NewRole"))
        settle()
        assertEquals(listOf("NewRole"), viewModel.subAgents.value.map { it.name })
        assertFalse(oldReturned.isCompleted)
        oldResult.complete(roleSnapshot("OldRole"))
        settle()
        assertTrue(oldReturned.isCompleted)
        assertEquals(listOf("NewRole"), viewModel.subAgents.value.map { it.name })
        assertNoGuestFreezeForExplicitSkillOperations()
    }

    @Test
    fun compactionEffortFollowsPreferencesAndSurvivesClearingTheDedicatedModel() {
        assertEquals(ReasoningEffort.LOW, viewModel.compactionReasoningEffort.value)
        compactionEfforts.value = ReasoningEffort.HIGH
        settle()
        assertEquals(ReasoningEffort.HIGH, viewModel.compactionReasoningEffort.value)

        viewModel.clearCompactionModel()
        settle()
        coVerify(exactly = 0) { generalSettings.setCompactionReasoningEffort(any()) }
        viewModel.setCompactionReasoningEffort(ReasoningEffort.NONE)
        settle()
        coVerify(exactly = 1) { generalSettings.setCompactionReasoningEffort(ReasoningEffort.NONE) }
    }

    @Test
    fun sftpChannelLimitCollectsRepositoryChangesAndPersistsThroughTheRepository() {
        assertEquals(3, viewModel.sftpChannelLimit.value)
        sftpChannelLimits.value = 7
        settle()
        assertEquals(7, viewModel.sftpChannelLimit.value)
        coEvery { generalSettings.setSftpChannelLimit(5) } coAnswers {
            sftpChannelLimits.value = 5
        }

        val write = viewModel.setSftpChannelLimit(5)
        settle()

        assertTrue(write.isCompleted)
        coVerify(exactly = 1) { generalSettings.setSftpChannelLimit(5) }
        assertEquals(5, viewModel.sftpChannelLimit.value)
    }

    @Test
    fun metadataSameIdResetRebuildsNullableAndEmptyFieldsFromAutoRatherThanMergedCache() = runTest(dispatcher.scheduler) {
        val old = metadata("sample").copy(inputCostUsdPerM = 8.0, reasoningLevels = listOf("high"),
            reasoningCanDisable = true, reasoningBudgetMin = 100, reasoningBudgetMax = 900,
            reasoningDefaultLevel = "high")
        val auto = metadata("sample").copy(reasoningLevels = emptyList())
        metadataStore.replace("a", null, "sample", old)
        coEvery { metadataService.resolveAll("a", ProviderType.OPENAI, any()) } returns mapOf("sample" to old)
        coEvery { metadataService.resolveAuto(ProviderType.OPENAI, "sample") } returns auto
        viewModel.resolveModelMetadata("a", ProviderType.OPENAI, listOf("sample"))
        runCurrent()
        assertEquals(old, viewModel.modelMetadata.value["a:sample"])
        val saved = viewModel.replaceCustomModelMetadata(metadataConfig(), "sample", "sample", auto)
        assertEquals(auto, saved)
        val cached = requireNotNull(viewModel.modelMetadata.value["a:sample"])
        assertNull(cached.inputCostUsdPerM)
        assertTrue(cached.reasoningLevels.orEmpty().isEmpty())
        assertFalse(cached.reasoningCanDisable)
        assertNull(cached.reasoningBudgetMin)
        assertNull(cached.reasoningBudgetMax)
        assertNull(cached.reasoningDefaultLevel)
        assertEquals(auto, metadataStore.get("a", "sample"))
        assertEquals(auto, viewModel.modelMetadataForEditing("a", ProviderType.OPENAI, "sample"))
    }

    @Test
    fun metadataSameIdSaveWithNewTypeRejectsOldResolveAndPublishesNewCache() = runTest(dispatcher.scheduler) {
        val late = CompletableDeferred<Map<String, ModelMetadata>>()
        coEvery { metadataService.resolveAll("a", ProviderType.OPENAI, any()) } coAnswers { late.await() }
        val auto = metadata("sample", 9000).copy(reasoningLevels = emptyList())
        coEvery { metadataService.resolveAuto(ProviderType.GEMINI, "sample") } returns auto
        viewModel.resolveModelMetadata("a", ProviderType.OPENAI, listOf("sample"))
        runCurrent()
        viewModel.replaceCustomModelMetadata(metadataConfig(type = ProviderType.GEMINI), "sample", "sample", auto)
        late.complete(mapOf("sample" to metadata("sample", 1).copy(inputCostUsdPerM = 99.0, reasoningLevels = listOf("high"))))
        runCurrent()
        val cached = requireNotNull(viewModel.modelMetadata.value["a:sample"])
        assertEquals(9000, cached.contextTokens)
        assertNull(cached.inputCostUsdPerM)
        assertTrue(cached.reasoningLevels.orEmpty().isEmpty())
        assertEquals(auto, metadataStore.get("a", "sample"))
    }

    @Test
    fun metadataLateResolveAndLoadAllCannotRestoreRenamedKeyOrOverwriteSuccessfulSave() = runTest(dispatcher.scheduler) {
        metadataProviderFlow.value = listOf(metadataConfig())
        runCurrent()
        val first = CompletableDeferred<Map<String, ModelMetadata>>()
        val second = CompletableDeferred<Map<String, ModelMetadata>>()
        var reads = 0
        coEvery { metadataService.resolveAll("a", ProviderType.OPENAI, any()) } coAnswers {
            if (++reads == 1) first.await() else second.await()
        }
        coEvery { metadataService.resolveAuto(ProviderType.OPENAI, "renamed") } returns metadata("renamed", 9000)
        viewModel.resolveModelMetadata("a", ProviderType.OPENAI, listOf("sample"))
        viewModel.loadAllModelMetadata()
        runCurrent()
        assertEquals(2, reads)
        viewModel.replaceCustomModelMetadata(metadataConfig(models = listOf("renamed")), "sample", "renamed", metadata("renamed", 9000))
        first.complete(mapOf("sample" to metadata("sample", 1)))
        second.complete(mapOf("sample" to metadata("sample", 2)))
        runCurrent()
        assertFalse(viewModel.modelMetadata.value.containsKey("a:sample"))
        assertEquals(9000, viewModel.modelMetadata.value["a:renamed"]!!.contextTokens)
        viewModel.loadAllModelMetadata()
        runCurrent()
        assertEquals("The old repository snapshot cannot re-register a renamed id", 2, reads)
        assertFalse(viewModel.modelMetadata.value.containsKey("a:sample"))
    }

    @Test
    fun metadataOldTypeLoadsCannotClearNewTypeCacheAndOtherProvidersStayIndependent() = runTest(dispatcher.scheduler) {
        metadataProviderFlow.value = listOf(metadataConfig())
        runCurrent()
        val old = CompletableDeferred<Map<String, ModelMetadata>>()
        coEvery { metadataService.resolveAll("a", ProviderType.OPENAI, any()) } coAnswers { old.await() }
        coEvery { metadataService.resolveAll("a", ProviderType.GEMINI, any()) } returns mapOf("sample" to metadata("sample", 9000))
        coEvery { metadataService.resolveAll("b", ProviderType.OPENAI, any()) } returns mapOf("sample" to metadata("sample", 8000))
        viewModel.resolveModelMetadata("a", ProviderType.OPENAI, listOf("sample"))
        runCurrent()
        viewModel.resolveModelMetadata("a", ProviderType.GEMINI, listOf("sample"))
        viewModel.resolveModelMetadata("b", ProviderType.OPENAI, listOf("sample"))
        runCurrent()
        old.complete(mapOf("sample" to metadata("sample", 1)))
        runCurrent()
        viewModel.loadAllModelMetadata()
        runCurrent()
        assertEquals(9000, viewModel.modelMetadata.value["a:sample"]!!.contextTokens)
        assertEquals(8000, viewModel.modelMetadata.value["b:sample"]!!.contextTokens)
        coEvery { metadataService.resolveAuto(ProviderType.GEMINI, "sample") } returns metadata("sample", 10_000)
        viewModel.replaceCustomModelMetadata(metadataConfig(type = ProviderType.GEMINI), "sample", "sample", metadata("sample", 10_000))
        assertEquals(10_000, viewModel.modelMetadata.value["a:sample"]!!.contextTokens)
        assertEquals(8000, viewModel.modelMetadata.value["b:sample"]!!.contextTokens)
    }

    @Test
    fun metadataSaveFailureRestoresOldStoreAndKeepsCachedDraftSource() = runTest(dispatcher.scheduler) {
        val old = metadata("sample")
        val otherProvider = metadata("sample", 8000)
        metadataStore.replace("a", null, "sample", old)
        metadataStore.replace("b", null, "sample", otherProvider)
        coEvery { metadataService.resolveAll("a", ProviderType.OPENAI, listOf("sample")) } returns mapOf("sample" to old)
        coEvery { metadataService.resolveAll("b", ProviderType.OPENAI, listOf("sample")) } returns mapOf("sample" to otherProvider)
        viewModel.resolveModelMetadata("a", ProviderType.OPENAI, listOf("sample"))
        viewModel.resolveModelMetadata("b", ProviderType.OPENAI, listOf("sample"))
        runCurrent()
        val beforeCache = viewModel.modelMetadata.value
        assertEquals(mapOf("a:sample" to old, "b:sample" to otherProvider), beforeCache)
        coEvery { metadataService.resolveAuto(ProviderType.OPENAI, "renamed") } returns metadata("renamed", 9000)
        coEvery { providerRepository.saveProvider(any()) } throws IOException("fixture provider write failed")
        val before = metadataStore.all()
        try {
            viewModel.replaceCustomModelMetadata(metadataConfig(models = listOf("renamed")), "sample", "renamed", metadata("renamed", 9000))
            org.junit.Assert.fail("Provider failure must reach the form")
        } catch (expected: IOException) {
            assertEquals("fixture provider write failed", expected.message)
        }
        assertEquals(before, metadataStore.all())
        assertEquals(beforeCache, viewModel.modelMetadata.value)
        assertFalse(viewModel.modelMetadata.value.containsKey("a:renamed"))
    }

    @Test
    fun metadataCommitFinishesProviderAndCacheAfterCallingPageIsCancelled() = runTest(dispatcher.scheduler) {
        metadataStore.replace("a", null, "sample", metadata("sample"))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { metadataService.resolveAuto(ProviderType.OPENAI, "renamed") } returns metadata("renamed", 9000)
        coEvery { providerRepository.saveProvider(any()) } coAnswers { entered.complete(Unit); release.await() }
        val job = launch {
            viewModel.replaceCustomModelMetadata(metadataConfig(models = listOf("renamed")), "sample", "renamed", metadata("renamed", 9000))
        }
        entered.await()
        assertTrue(File(metadataFiles.root, "custom-model-metadata.json").readText().contains("a:renamed"))
        job.cancel()
        release.complete(Unit)
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(setOf("a:renamed"), metadataStore.all().keys)
        assertEquals(9000, viewModel.modelMetadata.value["a:renamed"]!!.contextTokens)
        coVerify(exactly = 1) { providerRepository.saveProvider(match { it.models == listOf("renamed") }) }
    }

    @Test
    fun metadataCleanupFailureDoesNotRollBackCommittedProviderOrMetadata() = runTest(dispatcher.scheduler) {
        val oldConfig = metadataConfig().copy(selectedModel = "sample")
        metadataProviderFlow.value = listOf(oldConfig)
        runCurrent()
        metadataStore.replace("a", null, "sample", metadata("sample"))
        coEvery { providerRepository.setSelectedModel(any(), any()) } throws IOException("fixture preference cleanup failed")
        coEvery { metadataService.resolveAuto(ProviderType.OPENAI, "renamed") } returns metadata("renamed", 9000)
        val saved = viewModel.replaceCustomModelMetadata(oldConfig.copy(models = listOf("renamed")), "sample", "renamed", metadata("renamed", 9000))
        assertEquals("renamed", saved.id)
        assertEquals(setOf("a:renamed"), metadataStore.all().keys)
        assertEquals(9000, viewModel.modelMetadata.value["a:renamed"]!!.contextTokens)
        coVerify(exactly = 1) { providerRepository.saveProvider(any()) }
        verify(exactly = 1) { FileLogger.w("SettingsViewModel", "清理已移除模型的偏好失败", any()) }
    }

    @Test
    fun metadataEditorSnapshotUsesSharedStoreAndPreservesUnexposedFields() = runTest(dispatcher.scheduler) {
        val custom = metadata("sample").copy(providerId = "custom-source", supportsCustomTemperature = true,
            modelType = ModelMetadata.ModelType.EMBEDDING, source = ModelMetadata.Source.MODELS_DEV,
            reasoningBudgetMin = 23, reasoningBudgetMax = 45, reasoningDefaultLevel = "high")
        metadataStore.replace("a", null, "sample", custom)
        coEvery { metadataService.resolveAuto(ProviderType.OPENAI, "sample") } returns metadata("sample", 9000)
        assertEquals(custom, viewModel.modelMetadataForEditing("a", ProviderType.OPENAI, "sample"))
    }

    @Test
    fun metadataOldFetchAfterDismissTypeChangeOrRenameDoesNotRegisterOldIds() = runTest(dispatcher.scheduler) {
        for (action in listOf("dismiss", "type", "rename")) {
            viewModel.resolveModelMetadata("a", ProviderType.OPENAI, emptyList())
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Result<com.aicode.feature.settings.data.remote.FetchModelsResult>>()
            coEvery { modelApi.fetchModels(any(), any(), ProviderType.OPENAI, any(), any()) } coAnswers {
                entered.complete(Unit)
                release.await()
            }
            coEvery { metadataService.resolveAll(any(), any(), any()) } returns emptyMap()
            coEvery { metadataService.resolveAuto(ProviderType.OPENAI, "renamed") } returns metadata("renamed", 9000)
            viewModel.fetchModels(metadataConfig())
            entered.await()
            assertEquals(FetchState.Loading, viewModel.fetchState.value)
            assertFalse(release.isCompleted)
            when (action) {
                "dismiss" -> viewModel.resetFetchState()
                "type" -> viewModel.resolveModelMetadata("a", ProviderType.GEMINI, emptyList())
                else -> viewModel.replaceCustomModelMetadata(metadataConfig(models = listOf("renamed")), "sample", "renamed", metadata("renamed", 9000))
            }
            release.complete(Result.success(com.aicode.feature.settings.data.remote.FetchModelsResult(
                listOf("sample"), com.aicode.feature.settings.data.remote.ModelTestResult(true, 1, "synthetic offline result")
            )))
            runCurrent()
            assertFalse(viewModel.fetchState.value is FetchState.Success)
            coVerify(exactly = 0) { metadataService.resolveAll("a", ProviderType.OPENAI, listOf("sample")) }
            viewModel.resetFetchState()
        }
    }

    private fun metadata(id: String, context: Int = 7000) = ModelMetadata(id = id, contextTokens = context)

    private fun metadataConfig(type: ProviderType = ProviderType.OPENAI, models: List<String> = listOf("sample")) =
        AIProviderConfig(id = "a", name = "offline fixture", type = type, apiKey = "", baseUrl = "fixture://offline", defaultModel = "", models = models)

    private fun createViewModel() = SettingsViewModel(
        context = RuntimeEnvironment.getApplication(),
        repository = providerRepository,
        modelApiService = modelApi,
        providerRequestConcurrencyLimiter = com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter(),
        modelMetadataService = metadataService,
        customModelMetadataStore = metadataStore,
        logSettingsRepository = mockk(relaxed = true) {
            every { levelFlow } returns MutableStateFlow(LogLevel.NONE)
        },
        themeSettingsRepository = mockk(relaxed = true) {
            every { themeModeFlow } returns MutableStateFlow(AppThemeMode.AUTO)
            every { themePresetIdFlow } returns MutableStateFlow<String?>(null)
            every { dynamicColorFlow } returns MutableStateFlow(false)
            every { chatTextScaleFlow } returns MutableStateFlow(ThemeSettingsRepository.DEFAULT_CHAT_TEXT_SCALE)
        },
        chatBubbleSettingsRepository = mockk(relaxed = true) {
            every { userStyleFlow } returns MutableStateFlow(ChatBubbleStyle.ORIGINAL)
            every { assistantStyleFlow } returns MutableStateFlow(ChatBubbleStyle.DOCUMENT)
        },
        backgroundSettingsRepository = mockk(relaxed = true) {
            every { imagePathFlow } returns MutableStateFlow<String?>(null)
            every { alphaFlow } returns MutableStateFlow(BackgroundSettingsRepository.DEFAULT_ALPHA)
            every { chatImagePathFlow } returns MutableStateFlow<String?>(null)
            every { chatAlphaFlow } returns MutableStateFlow(BackgroundSettingsRepository.DEFAULT_CHAT_ALPHA)
        },
        keepaliveSettingsRepository = mockk(relaxed = true) {
            every { enabledFlow } returns MutableStateFlow(false)
        },
        screenOnSettingsRepository = mockk(relaxed = true) {
            every { enabledFlow } returns MutableStateFlow(false)
        },
        agentSoundSettingsRepository = mockk(relaxed = true) {
            every { enabledFlow } returns MutableStateFlow(false)
        },
        liveNotificationSettingsRepository = mockk(relaxed = true) {
            every { enabledFlow } returns MutableStateFlow(false)
        },
        approvalNotificationSettingsRepository = mockk(relaxed = true) {
            every { enabledFlow } returns MutableStateFlow(false)
        },
        generalSettingsRepository = generalSettings,
        rootAccessSettingsRepository = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(RootAccessState())
        },
        rootCommandManager = mockk(relaxed = true),
        toolPermissionManager = mockk(relaxed = true),
        languageSettingsRepository = mockk(relaxed = true) {
            every { languageFlow } returns MutableStateFlow<String?>("en")
        },
        mcpConfigRepository = mockk(relaxed = true) {
            every { effectiveEntriesFlow } returns MutableStateFlow(emptyList())
        },
        mcpManager = mockk(relaxed = true) {
            every { statuses } returns MutableStateFlow(emptyList())
        },
        permissionRulesRepository = mockk(relaxed = true) {
            every { currentProjectNameFlow } returns MutableStateFlow<String?>(null)
            every { globalRulesFlow } returns MutableStateFlow(emptyList())
            every { currentProjectRulesFlow } returns MutableStateFlow(emptyList())
        },
        skillRepository = skillRepository,
        agentDefinitionRepository = agentRepository,
        agentDefinitionConfigRepository = mockk(relaxed = true) {
            every { changes } returns agentChanges
        },
        toolRegistry = mockk(relaxed = true),
        skillConfigRepository = mockk(relaxed = true) {
            every { changes } returns skillChanges
        },
        visionModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow("")
            every { modelFlow } returns MutableStateFlow("")
        },
        imageGenModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow("")
            every { modelFlow } returns MutableStateFlow("")
        },
        compactionModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow("")
            every { modelFlow } returns MutableStateFlow("")
        },
        titleModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow("")
            every { modelFlow } returns MutableStateFlow("")
        },
        subagentTierSettingsRepository = mockk(relaxed = true) {
            every { selectionFlow(any()) } returns MutableStateFlow(SubagentTierSelection())
        },
        defaultModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns MutableStateFlow("")
            every { modelFlow } returns MutableStateFlow("")
        },
        containerSettingsRepository = containerSettings,
        containerImageCatalog = mockk(relaxed = true) {
            every { catalog } returns MutableStateFlow(ContainerImageCatalogData())
        },
        containerImageDownloader = mockk(relaxed = true),
        containerImageVersionProbe = mockk(relaxed = true),
        containerInstaller = containerInstaller,
        localRuntimeUserActions = runtimeActions,
        containerOsDetector = mockk(relaxed = true) {
            every { osMap } returns MutableStateFlow(emptyMap())
        },
        executionModeRepository = executionModeRepository,
        executionModeHolder = executionModeHolder,
        remoteSshConnection = mockk(relaxed = true) {
            every { connectionState } returns connectionStates
            every { identityState } returns remoteIdentities
        },
        remoteRepository = mockk(relaxed = true) {
            every { getConnections() } returns MutableStateFlow(emptyList())
        },
        llmCallRecordDao = mockk(relaxed = true) {
            every { getDayStats(any(), any(), any(), any()) } returns MutableStateFlow(emptyList())
            every { getTrendStats(any(), any(), any(), any(), any(), any()) } returns MutableStateFlow(emptyList())
            every { getSummary(any(), any(), any()) } returns MutableStateFlow(CallSummary(0, 0, 0, 0, 0, 0, null, null))
            every { getProviderStats(any(), any(), any()) } returns MutableStateFlow(emptyList())
            every { getModelStats(any(), any(), any()) } returns MutableStateFlow(emptyList())
            every { getModelProviderCostStats(any(), any(), any()) } returns MutableStateFlow(emptyList())
            every { getCallsCount(any(), any(), any(), any(), any()) } returns MutableStateFlow(0)
            every { getRecentCalls(any(), any(), any(), any(), any(), any(), any()) } returns MutableStateFlow(emptyList())
        },
        modelCostCalculator = mockk(relaxed = true),
        updateCheckSettingsRepository = mockk(relaxed = true) {
            every { autoCheckEnabled } returns false
            every { channel } returns UpdateChannel.STABLE
            every { downloadMirror } returns ""
        },
        updateCheckService = mockk(relaxed = true),
        apkDownloader = mockk(relaxed = true),
        apkVerifier = mockk(relaxed = true),
        providerDashboardRunner = mockk(relaxed = true),
        terminalSettingsRepository = mockk(relaxed = true) {
            every { settingsFlow } returns MutableStateFlow(TerminalSettings())
        },
        proxySettingsRepository = mockk(relaxed = true) {
            every { config } returns MutableStateFlow(ProxyConfig())
        },
        definitionExecutionContextFactory = definitionFactory
    )

    private fun connectRemoteDefinitions(
        source: String = "fixture-a",
        skillName: String = "RemoteSkill",
        roleName: String = "RemoteRole"
    ) {
        val identity = RemoteConnectionIdentity(mockk(), "/home/fixture")
        currentSource = "remote-definitions:$source:${identity.generation}"
        agentSource = "remote-subagents:$source:${identity.generation}"
        nextSnapshot = snapshot(entry(skillName, SkillScope.GLOBAL))
        agentSnapshot = roleSnapshot(roleName)
        readSnapshot = { nextSnapshot }
        readAgentSnapshot = { agentSnapshot }
        executionModeHolder.setMode(ExecutionMode.REMOTE_SSH)
        remoteIdentities.value = identity
        connectionStates.value = ConnectionState.CONNECTED
        settle()
        assertEquals(listOf(skillName), viewModel.skills.value.map { it.name })
        assertEquals(listOf(roleName), viewModel.subAgents.value.map { it.name })
    }

    private fun roleSnapshot(name: String) = AgentDefinitionRepository.DefinitionSnapshot(
        agentSource,
        listOf(AgentDefinitionEntry(AgentDefinition(name = name, description = "fixture-role-$name", prompt = "body"), AgentDefinitionScope.GLOBAL)),
        emptySet()
    )

    private fun publish(vararg entries: SkillEntry) {
        nextSnapshot = snapshot(*entries)
        readSnapshot = { nextSnapshot }
        viewModel.refreshSkills()
        settle()
        assertEquals(entries.map { it.skill.name }, viewModel.skills.value.map { it.name })
    }

    private fun snapshot(vararg entries: SkillEntry) =
        DefinitionSnapshot(currentSource, entries.toList(), emptySet())

    private fun entry(name: String, scope: SkillScope, requiredTools: List<String> = emptyList()) = SkillEntry(
        Skill(
            name = name,
            description = "fixture-description-$name",
            requiredTools = requiredTools,
            instructions = "fixture-instructions-$name"
        ),
        scope
    )

    private fun uiEntry(
        name: String,
        scope: SkillScope,
        disabled: Boolean = false,
        requiredTools: List<String> = emptyList()
    ) = SkillUiEntry(
        name = name,
        description = "fixture-description-$name",
        scope = scope,
        disabled = disabled,
        instructions = "fixture-instructions-$name",
        requiredTools = requiredTools
    )

    private fun assertNoGuestFreezeForExplicitSkillOperations() {
        coVerify(exactly = 0) { definitionFactory.freeze(any(), any(), any()) }
    }

    private fun settle() = dispatcher.scheduler.runCurrent()
}
