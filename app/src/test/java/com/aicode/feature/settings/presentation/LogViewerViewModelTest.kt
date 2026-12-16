package com.aicode.feature.settings.presentation

import android.app.Application
import android.content.Intent
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.core.util.AILogger
import com.aicode.core.util.FileLogger
import com.aicode.core.util.LogLevel
import com.aicode.feature.agent.domain.container.ConnectionState
import com.aicode.feature.agent.domain.container.ContainerImageCatalogData
import com.aicode.feature.agent.domain.container.RemoteConnectionIdentity
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.root.RootAccessState
import com.aicode.feature.agent.domain.skill.SkillRepository
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.agent.domain.subagent.SubagentTierSelection
import com.aicode.feature.settings.data.repository.AppThemeMode
import com.aicode.feature.settings.data.repository.BackgroundSettingsRepository
import com.aicode.feature.settings.data.repository.ChatBubbleStyle
import com.aicode.feature.settings.data.repository.ExecutionModeHolder
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ProxyConfig
import com.aicode.feature.settings.data.repository.StartupSessionMode
import com.aicode.feature.settings.data.repository.ThemeSettingsRepository
import com.aicode.feature.settings.data.repository.UpdateChannel
import com.aicode.feature.terminal.data.repository.TerminalSettings
import io.mockk.Runs
import io.mockk.coEvery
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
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
class LogViewerViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private val appFile = file("log-2000-01-01.txt", "app-generation-a")
    private val aiFile = file("ai-fixture.txt", "ai-listing-a")
    private val crashFile = file("crash-fixture.txt", "crash-generation-a")
    @Volatile
    private var availableFiles = mapOf(
        LogSourceTab.APP to listOf(appFile),
        LogSourceTab.AI to listOf(aiFile),
        LogSourceTab.CRASH to listOf(crashFile)
    )
    @Volatile
    private var aiBlocksByFile = mapOf(aiFile.fileName to listOf(block("stable-a", seq = 1)))
    private val gates = mutableListOf<IoGate<*>>()
    private lateinit var viewModel: SettingsViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(LogViewerHelper, FileLogger, AILogger)
        every { LogViewerHelper.listFiles(any()) } answers { availableFiles[firstArg()].orEmpty() }
        every { LogViewerHelper.readFilteredAppLogTail(any(), any(), any(), any(), any()) } returns
            tail("current app")
        every { LogViewerHelper.indexAiLogFile(any()) } answers { aiBlocksByFile[firstArg()].orEmpty() }
        every { LogViewerHelper.readCrashTraceText(any()) } returns tail("current crash")
        every { LogViewerHelper.readAiBlockDetail(any(), any()) } returns detail("current detail")
        every { LogViewerHelper.buildShareSingleFileIntent(any(), any(), any(), any()) } returns
            Intent("fixture.share.default")
        every { LogViewerHelper.buildShareAllZipIntent(any(), any()) } returns null
        every { FileLogger.clearLogs() } returns 0L
        every { FileLogger.clearCrashTraces() } returns 0L
        every { FileLogger.deleteLogFile(any()) } returns true
        every { FileLogger.deleteCrashTraceFile(any()) } returns true
        every { FileLogger.w(any(), any(), any()) } just Runs
        every { AILogger.clearLogs() } returns 0L
        every { AILogger.deleteLogFile(any()) } returns true
        viewModel = createViewModel()
        store.put("log-viewer", viewModel)
        settle()
        viewModel.setLogViewerActive(true)
    }

    @After
    fun tearDown() {
        try {
            if (::viewModel.isInitialized) {
                val children = viewModel.viewModelScope.coroutineContext.job.children.toList()
                store.clear()
                gates.forEach { it.close() }
                awaitCondition("view model jobs to finish") { children.all { it.isCompleted } }
            }
        } finally {
            unmockkObject(LogViewerHelper, FileLogger, AILogger)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun rapidSourceChangesCannotBeOverwrittenByLateAppOrAiLoads() {
        val oldApp = gate<TailLinesResult>()
        val oldAi = gate<List<AiLogBlock>>()
        every { LogViewerHelper.readFilteredAppLogTail(any(), any(), any(), any(), any()) } answers {
            oldApp.read()
        }
        every { LogViewerHelper.indexAiLogFile(aiFile.fileName) } answers { oldAi.read() }

        val appLoad = startJob { viewModel.refreshLogs() }
        awaitCondition("app read to enter IO") { oldApp.entered.isCompleted }
        val aiLoad = startJob { viewModel.selectLogSource(LogSourceTab.AI) }
        awaitCondition("AI index to enter IO") { oldAi.entered.isCompleted }
        val crashLoad = startJob { viewModel.selectLogSource(LogSourceTab.CRASH) }
        awaitJobs(crashLoad)
        val newest = viewModel.logViewerState.value
        assertEquals(LogSourceTab.CRASH, newest.source)
        assertEquals("current crash", newest.content)
        assertFalse(newest.loading)

        oldAi.release.complete(listOf(block("obsolete-ai", seq = 1)))
        oldApp.release.complete(tail("obsolete app"))
        awaitJobs(appLoad, aiLoad)

        assertTrue(appLoad.isCancelled)
        assertTrue(aiLoad.isCancelled)
        assertEquals(newest, viewModel.logViewerState.value)
    }

    @Test
    fun selectingAnotherListedFileRejectsAnOlderReadOfThePreviousFile() {
        val newerFile = file("log-2000-01-02.txt", "app-generation-b")
        availableFiles = availableFiles + (LogSourceTab.APP to listOf(appFile, newerFile))
        loadApp()
        val oldRead = gate<TailLinesResult>()
        every {
            LogViewerHelper.readFilteredAppLogTail(appFile.fileName, any(), any(), any(), any())
        } answers { oldRead.read() }
        every {
            LogViewerHelper.readFilteredAppLogTail(newerFile.fileName, any(), any(), any(), any())
        } returns tail("selected new file")

        val previous = startJob { viewModel.refreshLogs() }
        awaitCondition("previous file read to enter IO") { oldRead.entered.isCompleted }
        val selected = startJob { viewModel.selectLogFile(newerFile.fileName) }
        awaitJobs(selected)
        assertEquals(newerFile.fileName, viewModel.logViewerState.value.selectedFileName)
        assertEquals("selected new file", viewModel.logViewerState.value.content)
        val newest = viewModel.logViewerState.value

        oldRead.release.complete(tail("obsolete previous file"))
        awaitJobs(previous)

        assertTrue(previous.isCancelled)
        assertEquals(newest, viewModel.logViewerState.value)
    }

    @Test
    fun leavingPageCancelsLoadAndIgnoresLateDataAndSilentRefresh() {
        val read = gate<TailLinesResult>()
        every { LogViewerHelper.readFilteredAppLogTail(any(), any(), any(), any(), any()) } answers {
            read.read()
        }
        val loading = startJob { viewModel.refreshLogs() }
        awaitCondition("app read to enter IO") { read.entered.isCompleted }
        assertTrue(viewModel.logViewerState.value.loading)

        viewModel.setLogViewerActive(false)
        assertFalse(viewModel.logViewerState.value.loading)
        val closed = viewModel.logViewerState.value
        viewModel.refreshLogs(silent = true)
        read.release.complete(tail("late page data"))
        awaitJobs(loading)

        assertTrue(loading.isCancelled)
        assertEquals(closed, viewModel.logViewerState.value)
        verify(exactly = 1) { LogViewerHelper.listFiles(LogSourceTab.APP) }
    }

    @Test
    fun leavingPageCancelsDetailWithoutCachingLateResult() {
        loadAi()
        val read = gate<AiLogDetail>()
        every { LogViewerHelper.readAiBlockDetail(aiFile.fileName, any()) } answers { read.read() }
        val loading = startJob { viewModel.loadAiBlockDetail("stable-a") }
        awaitCondition("AI detail to enter IO") { read.entered.isCompleted }
        assertEquals(setOf("stable-a"), viewModel.logViewerState.value.aiDetailsLoading)

        viewModel.setLogViewerActive(false)
        assertTrue(viewModel.logViewerState.value.aiDetailsLoading.isEmpty())
        read.release.complete(detail("late detail"))
        awaitJobs(loading)

        assertTrue(loading.isCancelled)
        assertTrue(viewModel.logViewerState.value.aiBlockDetails.isEmpty())
        assertTrue(viewModel.logViewerState.value.aiDetailsLoading.isEmpty())
        assertNull(viewModel.logViewerState.value.error)
    }

    @Test
    fun detailsUseStableStringIdsWhenSequenceNumbersCollide() {
        val first = block("request@128-255", seq = 7)
        val second = block("request@1024-2047", seq = 7)
        aiBlocksByFile = mapOf(aiFile.fileName to listOf(first, second))
        every { LogViewerHelper.readAiBlockDetail(aiFile.fileName, first) } returns detail("first body")
        every { LogViewerHelper.readAiBlockDetail(aiFile.fileName, second) } returns detail("second body")
        loadAi()

        val firstLoad = startJob { viewModel.loadAiBlockDetail(first.id) }
        awaitJobs(firstLoad)
        val secondLoad = startJob { viewModel.loadAiBlockDetail(second.id) }
        awaitJobs(secondLoad)
        viewModel.loadAiBlockDetail(first.id)
        viewModel.loadAiBlockDetail("missing-stable-id")
        settle()

        assertEquals(
            mapOf(first.id to detail("first body"), second.id to detail("second body")),
            viewModel.logViewerState.value.aiBlockDetails
        )
        assertTrue(viewModel.logViewerState.value.aiDetailsLoading.isEmpty())
        verify(exactly = 1) { LogViewerHelper.readAiBlockDetail(aiFile.fileName, first) }
        verify(exactly = 1) { LogViewerHelper.readAiBlockDetail(aiFile.fileName, second) }
        verify(exactly = 2) { LogViewerHelper.readAiBlockDetail(any(), any()) }
    }

    @Test
    fun changedFileIdentityDropsCachedDetailsAndRejectsLateDetailsForTheSameId() {
        val cached = block("cached-id", seq = 1)
        val pending = block("pending-id", seq = 2)
        aiBlocksByFile = mapOf(aiFile.fileName to listOf(cached, pending))
        loadAi()
        awaitJobs(startJob { viewModel.loadAiBlockDetail(cached.id) })
        assertTrue(cached.id in viewModel.logViewerState.value.aiBlockDetails)
        val oldDetail = gate<AiLogDetail>()
        every { LogViewerHelper.readAiBlockDetail(aiFile.fileName, pending) } answers { oldDetail.read() }
        val detailLoad = startJob { viewModel.loadAiBlockDetail(pending.id) }
        awaitCondition("old generation detail to enter IO") { oldDetail.entered.isCompleted }

        val replacementBlocks = listOf(cached, pending).map { it.copy(fileIdentity = "generation-b") }
        aiBlocksByFile = mapOf(aiFile.fileName to replacementBlocks)
        awaitJobs(startJob { viewModel.refreshLogs() })
        assertEquals("generation-b", viewModel.logViewerState.value.selectedFileIdentity)
        assertTrue(viewModel.logViewerState.value.aiBlockDetails.isEmpty())
        oldDetail.release.complete(detail("obsolete generation-a body"))
        awaitJobs(detailLoad)
        assertTrue(detailLoad.isCancelled)
        assertTrue(viewModel.logViewerState.value.aiBlockDetails.isEmpty())

        val freshPending = replacementBlocks.last()
        every { LogViewerHelper.readAiBlockDetail(aiFile.fileName, freshPending) } returns detail("generation-b body")
        awaitJobs(startJob { viewModel.loadAiBlockDetail(freshPending.id) })
        assertEquals(detail("generation-b body"), viewModel.logViewerState.value.aiBlockDetails[freshPending.id])
        assertTrue(viewModel.logViewerState.value.aiDetailsLoading.isEmpty())
    }

    @Test
    fun detailCacheCountsAllThreeBodiesAndEvictsOlderEntriesAboveTwoMiCharacters() {
        val blocks = (1..3).map { block("cache-$it", seq = it) }
        aiBlocksByFile = mapOf(aiFile.fileName to blocks)
        val large = AiLogDetail(
            requestBody = "q".repeat(256 * 1024),
            responseBody = "s".repeat(256 * 1024),
            rawText = "r".repeat(512 * 1024)
        )
        every { LogViewerHelper.readAiBlockDetail(any(), any()) } returns large
        loadAi()
        awaitJobs(startJob { viewModel.loadAiBlockDetail(blocks[0].id) })
        awaitJobs(startJob { viewModel.loadAiBlockDetail(blocks[1].id) })
        assertEquals(setOf("cache-1", "cache-2"), viewModel.logViewerState.value.aiBlockDetails.keys)
        assertEquals(2 * 1024 * 1024, cachedCharacters())

        awaitJobs(startJob { viewModel.loadAiBlockDetail(blocks[2].id) })

        assertEquals(setOf("cache-2", "cache-3"), viewModel.logViewerState.value.aiBlockDetails.keys)
        assertEquals(2 * 1024 * 1024, cachedCharacters())
        assertTrue(viewModel.logViewerState.value.aiDetailsLoading.isEmpty())
    }

    @Test
    fun changedSourceDuringDetailTriggersRefreshInsteadOfCachingAnEmptySuccess() {
        loadAi()
        val oldBlock = viewModel.logViewerState.value.aiBlocks.single()
        val replacement = oldBlock.copy(fileIdentity = "generation-b", responseHeader = "replacement")
        aiBlocksByFile = mapOf(aiFile.fileName to listOf(replacement))
        every { LogViewerHelper.readAiBlockDetail(aiFile.fileName, oldBlock) } throws
            LogViewerHelper.SourceChangedException()

        val detailLoad = startJob { viewModel.loadAiBlockDetail(oldBlock.id) }
        awaitJobs(detailLoad)
        awaitCondition("source-change refresh to finish") {
            val state = viewModel.logViewerState.value
            !state.loading && state.selectedFileIdentity == "generation-b"
        }

        assertEquals(listOf(replacement), viewModel.logViewerState.value.aiBlocks)
        assertTrue(viewModel.logViewerState.value.aiBlockDetails.isEmpty())
        assertTrue(viewModel.logViewerState.value.aiDetailsLoading.isEmpty())
        assertNull(viewModel.logViewerState.value.error)
        verify(exactly = 2) { LogViewerHelper.indexAiLogFile(aiFile.fileName) }
    }

    @Test
    fun silentListRefreshPreservesDetailsAndNewReadErrorsPublishedWhileItsIoWasPending() {
        val completed = block("completed-during-refresh", seq = 1)
        val failed = block("failed-during-refresh", seq = 2)
        val blocks = listOf(completed, failed)
        aiBlocksByFile = mapOf(aiFile.fileName to blocks)
        loadAi()
        val listing = gate<List<AiLogBlock>>()
        every { LogViewerHelper.indexAiLogFile(aiFile.fileName) } answers { listing.read() }
        every { LogViewerHelper.readAiBlockDetail(aiFile.fileName, completed) } returns detail("fresh detail")
        every { LogViewerHelper.readAiBlockDetail(aiFile.fileName, failed) } throws
            IOException("synthetic detail failure during refresh")
        val refresh = startJob { viewModel.refreshLogs(silent = true) }
        awaitCondition("silent list index to enter IO") { listing.entered.isCompleted }

        awaitJobs(startJob { viewModel.loadAiBlockDetail(completed.id) })
        awaitJobs(startJob { viewModel.loadAiBlockDetail(failed.id) })
        val current = viewModel.logViewerState.value
        assertEquals(mapOf(completed.id to detail("fresh detail")), current.aiBlockDetails)
        assertEquals(
            RuntimeEnvironment.getApplication().getString(R.string.settings_log_read_failed, ""),
            current.error
        )
        listing.release.complete(blocks)
        awaitJobs(refresh)

        assertEquals(current.aiBlockDetails, viewModel.logViewerState.value.aiBlockDetails)
        assertEquals(current.error, viewModel.logViewerState.value.error)
        assertTrue(viewModel.logViewerState.value.aiDetailsLoading.isEmpty())
        assertFalse(viewModel.logViewerState.value.loading)
        verify(exactly = 2) { LogViewerHelper.indexAiLogFile(aiFile.fileName) }
    }

    @Test
    fun silentListRefreshDoesNotClearAStillPendingDetailLoadingFlag() {
        loadAi()
        val blocks = viewModel.logViewerState.value.aiBlocks
        val id = blocks.single().id
        val listing = gate<List<AiLogBlock>>()
        val reading = gate<AiLogDetail>()
        every { LogViewerHelper.indexAiLogFile(aiFile.fileName) } answers { listing.read() }
        every { LogViewerHelper.readAiBlockDetail(aiFile.fileName, any()) } answers { reading.read() }
        val refresh = startJob { viewModel.refreshLogs(silent = true) }
        awaitCondition("silent list index to enter IO") { listing.entered.isCompleted }
        val detailLoad = startJob { viewModel.loadAiBlockDetail(id) }
        awaitCondition("concurrent detail read to enter IO") { reading.entered.isCompleted }
        assertEquals(setOf(id), viewModel.logViewerState.value.aiDetailsLoading)

        listing.release.complete(blocks)
        awaitJobs(refresh)

        assertFalse(detailLoad.isCompleted)
        assertEquals(setOf(id), viewModel.logViewerState.value.aiDetailsLoading)
        assertTrue(viewModel.logViewerState.value.aiBlockDetails.isEmpty())
        viewModel.loadAiBlockDetail(id)
        settle()
        verify(exactly = 1) { LogViewerHelper.readAiBlockDetail(aiFile.fileName, any()) }
        reading.release.complete(detail("detail after list"))
        awaitJobs(detailLoad)
        assertEquals(detail("detail after list"), viewModel.logViewerState.value.aiBlockDetails[id])
        assertTrue(viewModel.logViewerState.value.aiDetailsLoading.isEmpty())
    }

    @Test
    fun mcpEntryForcesAppAndKeepsServerFilterAcrossRefreshAndRejectsUnknownFile() {
        loadAi()
        awaitJobs(startJob { viewModel.refreshLogs(filterServerName = "fixture-mcp-server") })
        val app = viewModel.logViewerState.value
        assertEquals(LogSourceTab.APP, app.source)
        assertEquals("fixture-mcp-server", app.filterServerName)
        assertEquals(appFile.fileName, app.selectedFileName)
        assertTrue(app.aiBlocks.isEmpty())
        verify(exactly = 1) {
            LogViewerHelper.readFilteredAppLogTail(
                appFile.fileName, "fixture-mcp-server", LogLevelFilter.ALL, null, 800
            )
        }

        viewModel.selectLogFile("unlisted-file.txt")
        settle()
        assertEquals(app, viewModel.logViewerState.value)
        verify(exactly = 1) { LogViewerHelper.listFiles(LogSourceTab.APP) }
        awaitJobs(startJob { viewModel.refreshLogs(silent = true) })
        assertEquals("fixture-mcp-server", viewModel.logViewerState.value.filterServerName)
        verify(exactly = 2) {
            LogViewerHelper.readFilteredAppLogTail(
                appFile.fileName, "fixture-mcp-server", LogLevelFilter.ALL, null, 800
            )
        }
    }

    @Test
    fun clearSuccessRefreshesOnlyAfterIoFinishesAndRejectsDuplicateOperations() {
        loadApp()
        val clearing = gate<Long>()
        every { FileLogger.clearLogs() } answers { clearing.read() }
        val clear = startJob { viewModel.clearLogs(currentSourceOnly = true) }
        awaitCondition("clear to enter IO") { clearing.entered.isCompleted }
        assertTrue(viewModel.logViewerState.value.operationRunning)
        verify(exactly = 1) { LogViewerHelper.listFiles(LogSourceTab.APP) }
        viewModel.clearLogs(currentSourceOnly = false)
        settle()
        verify(exactly = 1) { FileLogger.clearLogs() }
        verify(exactly = 0) { AILogger.clearLogs() }
        verify(exactly = 0) { FileLogger.clearCrashTraces() }

        availableFiles = availableFiles + (LogSourceTab.APP to emptyList())
        clearing.release.complete(123L)
        awaitJobs(clear)
        awaitCondition("cleared source refresh to finish") { !viewModel.logViewerState.value.loading }

        assertTrue(viewModel.logViewerState.value.files.isEmpty())
        assertNull(viewModel.logViewerState.value.selectedFileName)
        assertEquals("", viewModel.logViewerState.value.content)
        assertNull(viewModel.logViewerState.value.error)
        assertFalse(viewModel.logViewerState.value.operationRunning)
        verify(exactly = 2) { LogViewerHelper.listFiles(LogSourceTab.APP) }
    }

    @Test
    fun clearingAllSourcesRefreshesTheTabSelectedWhileClearingWasPending() {
        loadApp()
        val clearing = gate<Long>()
        every { FileLogger.clearLogs() } answers { clearing.read() }
        val clear = startJob { viewModel.clearLogs(currentSourceOnly = false) }
        awaitCondition("clear all to enter IO") { clearing.entered.isCompleted }
        awaitJobs(startJob { viewModel.selectLogSource(LogSourceTab.AI) })
        assertTrue(viewModel.logViewerState.value.aiBlocks.isNotEmpty())
        assertTrue(viewModel.logViewerState.value.operationRunning)

        availableFiles = LogSourceTab.entries.associateWith { emptyList<LogFileItem>() }
        clearing.release.complete(100L)
        awaitJobs(clear)
        awaitCondition("current tab to refresh after clear all") { !viewModel.logViewerState.value.loading }

        assertEquals(LogSourceTab.AI, viewModel.logViewerState.value.source)
        assertTrue(viewModel.logViewerState.value.files.isEmpty())
        assertTrue(viewModel.logViewerState.value.aiBlocks.isEmpty())
        assertNull(viewModel.logViewerState.value.selectedFileName)
        assertNull(viewModel.logViewerState.value.error)
        assertFalse(viewModel.logViewerState.value.operationRunning)
        verify(exactly = 1) { FileLogger.clearLogs() }
        verify(exactly = 1) { AILogger.clearLogs() }
        verify(exactly = 1) { FileLogger.clearCrashTraces() }
        verify(exactly = 2) { LogViewerHelper.listFiles(LogSourceTab.AI) }
    }

    @Test
    fun clearFailureReportsErrorWithoutRefreshingAndAllowsRetry() {
        loadApp()
        every { FileLogger.clearLogs() } throws IOException("synthetic clear failure")
        awaitJobs(startJob { viewModel.clearLogs(currentSourceOnly = true) })

        assertFalse(viewModel.logViewerState.value.operationRunning)
        assertEquals("current app", viewModel.logViewerState.value.content)
        assertEquals(operationFailedMessage(), viewModel.logViewerState.value.error)
        verify(exactly = 1) { LogViewerHelper.listFiles(LogSourceTab.APP) }

        every { FileLogger.clearLogs() } returns 12L
        val retry = startJob { viewModel.clearLogs(currentSourceOnly = true) }
        assertTrue(viewModel.logViewerState.value.operationRunning)
        assertNull(viewModel.logViewerState.value.error)
        awaitJobs(retry)
        awaitCondition("retry refresh to finish") { !viewModel.logViewerState.value.loading }
        assertFalse(viewModel.logViewerState.value.operationRunning)
        assertNull(viewModel.logViewerState.value.error)
        verify(exactly = 2) { LogViewerHelper.listFiles(LogSourceTab.APP) }
    }

    @Test
    fun clearCancellationDoesNotRefreshOrReportAnError() {
        loadApp()
        every { FileLogger.clearLogs() } throws CancellationException("synthetic clear cancellation")
        val clear = startJob { viewModel.clearLogs(currentSourceOnly = true) }
        awaitJobs(clear)

        assertTrue(clear.isCancelled)
        assertFalse(viewModel.logViewerState.value.operationRunning)
        assertNull(viewModel.logViewerState.value.error)
        assertEquals("current app", viewModel.logViewerState.value.content)
        verify(exactly = 1) { LogViewerHelper.listFiles(LogSourceTab.APP) }
    }

    @Test
    fun shareSuccessReturnsPreparedIntentWithoutLaunchingAnActivity() {
        loadApp()
        val shared = mutableListOf<Intent>()
        val errors = mutableListOf<String>()
        val prepared = Intent("fixture.share.single")
        val preparing = gate<Intent>()
        every {
            LogViewerHelper.buildShareSingleFileIntent(any(), LogSourceTab.APP, appFile.fileName, true)
        } answers { preparing.read() }
        val share = startJob { viewModel.prepareShareCurrentLog(true, shared::add, errors::add) }
        awaitCondition("share preparation to enter IO") { preparing.entered.isCompleted }
        assertTrue(viewModel.logViewerState.value.operationRunning)
        assertTrue(shared.isEmpty())
        viewModel.prepareShareAllLogs(false, shared::add, errors::add)
        settle()
        verify(exactly = 0) { LogViewerHelper.buildShareAllZipIntent(any(), any()) }

        preparing.release.complete(prepared)
        awaitJobs(share)

        assertEquals(1, shared.size)
        assertSame(prepared, shared.single())
        assertTrue(errors.isEmpty())
        assertFalse(viewModel.logViewerState.value.operationRunning)
        assertNull(viewModel.logViewerState.value.error)
    }

    @Test
    fun shareFailureAndNoFilesUseErrorCallbackAndCanRetry() {
        val shared = mutableListOf<Intent>()
        val errors = mutableListOf<String>()
        viewModel.prepareShareCurrentLog(false, shared::add, errors::add)
        assertEquals(listOf(noFilesMessage()), errors)
        assertFalse(viewModel.logViewerState.value.operationRunning)
        verify(exactly = 0) { LogViewerHelper.buildShareSingleFileIntent(any(), any(), any(), any()) }
        errors.clear()
        every { LogViewerHelper.buildShareAllZipIntent(any(), false) } throws
            IOException("synthetic export failure")

        awaitJobs(startJob { viewModel.prepareShareAllLogs(false, shared::add, errors::add) })
        assertEquals(listOf(operationFailedMessage()), errors)
        assertTrue(shared.isEmpty())
        assertFalse(viewModel.logViewerState.value.operationRunning)
        errors.clear()
        every { LogViewerHelper.buildShareAllZipIntent(any(), false) } returns null
        awaitJobs(startJob { viewModel.prepareShareAllLogs(false, shared::add, errors::add) })
        assertEquals(listOf(noFilesMessage()), errors)
        assertTrue(shared.isEmpty())
        assertFalse(viewModel.logViewerState.value.operationRunning)
        errors.clear()
        val recovered = Intent("fixture.share.archive")
        every { LogViewerHelper.buildShareAllZipIntent(any(), false) } returns recovered
        awaitJobs(startJob { viewModel.prepareShareAllLogs(false, shared::add, errors::add) })
        assertEquals(listOf(recovered), shared)
        assertTrue(errors.isEmpty())
        assertFalse(viewModel.logViewerState.value.operationRunning)
    }

    @Test
    fun shareCancellationDoesNotCallSuccessOrError() {
        val shared = mutableListOf<Intent>()
        val errors = mutableListOf<String>()
        every { LogViewerHelper.buildShareAllZipIntent(any(), false) } throws
            CancellationException("synthetic export cancellation")
        val share = startJob { viewModel.prepareShareAllLogs(false, shared::add, errors::add) }
        awaitJobs(share)

        assertTrue(share.isCancelled)
        assertTrue(shared.isEmpty())
        assertTrue(errors.isEmpty())
        assertFalse(viewModel.logViewerState.value.operationRunning)
        assertNull(viewModel.logViewerState.value.error)
    }

    @Test
    fun leavingPageBeforeQueuedShareStartsRestoresOperationStateAndAllowsRetry() {
        val shared = mutableListOf<Intent>()
        val errors = mutableListOf<String>()
        val queued = startJob { viewModel.prepareShareAllLogs(false, shared::add, errors::add) }
        assertTrue(viewModel.logViewerState.value.operationRunning)

        viewModel.setLogViewerActive(false)
        awaitJobs(queued)

        assertTrue(queued.isCancelled)
        assertTrue(shared.isEmpty())
        assertTrue(errors.isEmpty())
        assertFalse(viewModel.logViewerState.value.operationRunning)
        verify(exactly = 0) { LogViewerHelper.buildShareAllZipIntent(any(), any()) }

        viewModel.setLogViewerActive(true)
        val retryIntent = Intent("fixture.share.retry-after-leaving")
        every { LogViewerHelper.buildShareAllZipIntent(any(), false) } returns retryIntent
        awaitJobs(startJob { viewModel.prepareShareAllLogs(false, shared::add, errors::add) })
        assertEquals(listOf(retryIntent), shared)
        assertTrue(errors.isEmpty())
        assertFalse(viewModel.logViewerState.value.operationRunning)
    }

    @Test
    fun lateShareCompletionAfterReentryDoesNotClearNewOperationOrCallBack() {
        val shared = mutableListOf<Intent>()
        val errors = mutableListOf<String>()
        val oldPreparation = gate<Intent>()
        val currentPreparation = gate<Intent>()
        every { LogViewerHelper.buildShareAllZipIntent(any(), false) } answers { oldPreparation.read() }
        every { LogViewerHelper.buildShareAllZipIntent(any(), true) } answers { currentPreparation.read() }
        val oldShare = startJob { viewModel.prepareShareAllLogs(false, shared::add, errors::add) }
        awaitCondition("old share preparation to enter IO") { oldPreparation.entered.isCompleted }

        viewModel.setLogViewerActive(false)
        assertFalse(viewModel.logViewerState.value.operationRunning)
        viewModel.setLogViewerActive(true)
        val currentShare = startJob { viewModel.prepareShareAllLogs(true, shared::add, errors::add) }
        awaitCondition("new share preparation to enter IO") { currentPreparation.entered.isCompleted }
        assertFalse(oldShare.isCompleted)
        assertTrue(viewModel.logViewerState.value.operationRunning)

        oldPreparation.release.complete(Intent("fixture.share.obsolete-after-reentry"))
        awaitJobs(oldShare)

        assertTrue(oldShare.isCancelled)
        assertFalse(currentShare.isCompleted)
        assertTrue(viewModel.logViewerState.value.operationRunning)
        assertTrue(shared.isEmpty())
        assertTrue(errors.isEmpty())
        assertNull(viewModel.logViewerState.value.error)
        viewModel.prepareShareAllLogs(true, shared::add, errors::add)
        settle()
        verify(exactly = 1) { LogViewerHelper.buildShareAllZipIntent(any(), true) }

        val currentIntent = Intent("fixture.share.current-after-reentry")
        currentPreparation.release.complete(currentIntent)
        awaitJobs(currentShare)

        assertEquals(listOf(currentIntent), shared)
        assertTrue(errors.isEmpty())
        assertFalse(viewModel.logViewerState.value.operationRunning)
        assertNull(viewModel.logViewerState.value.error)
        verify(exactly = 1) { LogViewerHelper.buildShareAllZipIntent(any(), false) }
    }

    @Test
    fun leavingPageCancelsShareAndNeverCallsBackWhenItsIoReturnsLater() {
        val shared = mutableListOf<Intent>()
        val errors = mutableListOf<String>()
        val preparing = gate<Intent>()
        every { LogViewerHelper.buildShareAllZipIntent(any(), false) } answers { preparing.read() }
        val share = startJob { viewModel.prepareShareAllLogs(false, shared::add, errors::add) }
        awaitCondition("archive preparation to enter IO") { preparing.entered.isCompleted }

        viewModel.setLogViewerActive(false)
        preparing.release.complete(Intent("fixture.share.obsolete"))
        awaitJobs(share)

        assertTrue(share.isCancelled)
        assertTrue(shared.isEmpty())
        assertTrue(errors.isEmpty())
        assertFalse(viewModel.logViewerState.value.operationRunning)
        assertNull(viewModel.logViewerState.value.error)
    }

    private fun loadApp() = awaitJobs(startJob { viewModel.refreshLogs() })

    private fun loadAi() = awaitJobs(startJob { viewModel.selectLogSource(LogSourceTab.AI) })

    private fun startJob(action: () -> Unit): Job {
        val scope = viewModel.viewModelScope.coroutineContext.job
        val existing = scope.children.toSet()
        action()
        return scope.children.single { it !in existing }
    }

    private fun awaitJobs(vararg jobs: Job) =
        awaitCondition("requested log jobs to finish") { jobs.all { it.isCompleted } }

    private fun awaitCondition(description: String, predicate: () -> Boolean) = runBlocking {
        withTimeout(10_000) {
            while (true) {
                settle()
                if (predicate()) return@withTimeout
                delay(1)
            }
        }
        assertTrue(description, predicate())
    }

    private fun settle() = dispatcher.scheduler.runCurrent()

    private fun <T : Any> gate(): IoGate<T> = IoGate<T>().also { gates += it }

    private class IoGate<T : Any> {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<T?>()

        fun close() {
            release.complete(null)
        }

        fun read(): T = runBlocking {
            entered.complete(Unit)
            withTimeout(10_000) { release.await() }
                ?: throw CancellationException("synthetic IO gate closed")
        }
    }

    private fun cachedCharacters(): Int = viewModel.logViewerState.value.aiBlockDetails.values.sumOf {
        it.requestBody.length + (it.responseBody?.length ?: 0) + it.rawText.length
    }

    private fun file(name: String, identity: String) = LogFileItem(name, name, 128, 1, identity = identity)

    private fun block(id: String, seq: Int) = AiLogBlock(
        id = id,
        seq = seq,
        requestTime = "00:00:00",
        providerModel = "fixture/model",
        methodUrl = "POST fixture://request",
        fileIdentity = "generation-a"
    )

    private fun detail(body: String) = AiLogDetail(body, "synthetic response", body)

    private fun tail(line: String) = TailLinesResult(listOf(line), 1, false)

    private fun operationFailedMessage(): String =
        RuntimeEnvironment.getApplication().getString(R.string.log_operation_failed)

    private fun noFilesMessage(): String =
        RuntimeEnvironment.getApplication().getString(R.string.settings_log_no_files)

    private fun createViewModel() = SettingsViewModel(
        context = RuntimeEnvironment.getApplication(),
        repository = mockk(relaxed = true) {
            every { getAllProviders() } returns emptyFlow()
        },
        modelApiService = mockk(relaxed = true),
        providerRequestConcurrencyLimiter = com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter(),
        modelMetadataService = mockk(relaxed = true),
        customModelMetadataStore = mockk(relaxed = true),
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
        generalSettingsRepository = mockk(relaxed = true) {
            every { typewriterCharsPerSecondFlow } returns MutableStateFlow(GeneralSettingsRepository.DEFAULT_TYPEWRITER_CHARS_PER_SECOND)
            every { autoExpandReasoningFlow } returns MutableStateFlow(false)
            every { sftpChannelLimitFlow } returns MutableStateFlow(GeneralSettingsRepository.DEFAULT_SFTP_CHANNEL_LIMIT)
            every { autoRemoveStaleModelsFlow } returns MutableStateFlow(false)
            every { startupSessionModeFlow } returns MutableStateFlow(StartupSessionMode.NEW_SESSION)
            every { firstByteTimeoutSecFlow } returns MutableStateFlow(300)
            every { streamIdleTimeoutSecFlow } returns MutableStateFlow(300)
            every { maxNetworkRetriesFlow } returns MutableStateFlow(0)
            every { enterToSendFlow } returns MutableStateFlow(false)
            every { compactionThresholdPercentFlow } returns MutableStateFlow(85)
            every { compactionReasoningEffortFlow } returns MutableStateFlow(ReasoningEffort.LOW)
            every { sendFileMaxSizeMbFlow } returns MutableStateFlow(100)
            every { goalMaxTurnsFlow } returns MutableStateFlow(50)
            every { goalMaxTokensFlow } returns MutableStateFlow(500_000)
            every { deleteExternalWorkspaceSessionsFlow } returns MutableStateFlow(false)
            every { promptsAnnouncementShownHashFlow } returns emptyFlow()
        },
        rootAccessSettingsRepository = mockk(relaxed = true) {
            every { state } returns MutableStateFlow(RootAccessState())
        },
        rootCommandManager = mockk(relaxed = true),
        toolPermissionManager = mockk(relaxed = true),
        languageSettingsRepository = mockk(relaxed = true) {
            every { languageFlow } returns MutableStateFlow<String?>(null)
        },
        mcpConfigRepository = mockk(relaxed = true) {
            every { effectiveEntriesFlow } returns emptyFlow()
        },
        mcpManager = mockk(relaxed = true) {
            every { statuses } returns MutableStateFlow(emptyList())
        },
        permissionRulesRepository = mockk(relaxed = true) {
            every { currentProjectNameFlow } returns emptyFlow()
            every { globalRulesFlow } returns emptyFlow()
            every { currentProjectRulesFlow } returns emptyFlow()
        },
        skillRepository = mockk(relaxed = true) {
            every { sourceIdentity() } returns "synthetic-definitions"
            coEvery { readDefinitionSnapshot(any(), forceRefresh = true) } returns
                SkillRepository.DefinitionSnapshot("synthetic-definitions", emptyList(), emptySet())
        },
        agentDefinitionRepository = mockk(relaxed = true) {
            every { sourceIdentity() } returns "synthetic-definitions"
            coEvery { readDefinitionSnapshot(any(), forceRefresh = true) } returns
                AgentDefinitionRepository.DefinitionSnapshot("synthetic-definitions", emptyList(), emptySet())
        },
        agentDefinitionConfigRepository = mockk(relaxed = true) {
            every { changes } returns MutableSharedFlow()
        },
        toolRegistry = mockk(relaxed = true),
        skillConfigRepository = mockk(relaxed = true) {
            every { changes } returns MutableSharedFlow()
        },
        visionModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns emptyFlow()
            every { modelFlow } returns emptyFlow()
        },
        imageGenModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns emptyFlow()
            every { modelFlow } returns emptyFlow()
        },
        compactionModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns emptyFlow()
            every { modelFlow } returns emptyFlow()
        },
        titleModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns emptyFlow()
            every { modelFlow } returns emptyFlow()
        },
        subagentTierSettingsRepository = mockk(relaxed = true) {
            every { selectionFlow(any()) } returns MutableStateFlow(SubagentTierSelection())
        },
        defaultModelSettingsRepository = mockk(relaxed = true) {
            every { providerIdFlow } returns emptyFlow()
            every { modelFlow } returns emptyFlow()
        },
        containerSettingsRepository = mockk(relaxed = true) {
            every { activeProfileIdFlow } returns emptyFlow()
            every { defaultContainerIdFlow } returns emptyFlow()
            every { customProfilesFlow } returns emptyFlow()
            every { downloadedImagesFlow } returns emptyFlow()
            every { announcementShownHashFlow } returns emptyFlow()
        },
        containerImageCatalog = mockk(relaxed = true) {
            every { catalog } returns MutableStateFlow(ContainerImageCatalogData())
        },
        containerImageDownloader = mockk(relaxed = true),
        containerImageVersionProbe = mockk(relaxed = true),
        containerInstaller = mockk(relaxed = true),
        localRuntimeUserActions = mockk(relaxed = true),
        containerOsDetector = mockk(relaxed = true) {
            every { osMap } returns MutableStateFlow(emptyMap())
        },
        executionModeRepository = mockk(relaxed = true),
        executionModeHolder = ExecutionModeHolder(),
        remoteSshConnection = mockk(relaxed = true) {
            every { connectionState } returns MutableStateFlow(ConnectionState.DISCONNECTED)
            every { identityState } returns MutableStateFlow<RemoteConnectionIdentity?>(null)
        },
        remoteRepository = mockk(relaxed = true) {
            every { getConnections() } returns emptyFlow()
        },
        llmCallRecordDao = mockk(relaxed = true) {
            every { getDayStats(any(), any(), any(), any()) } returns emptyFlow()
            every { getTrendStats(any(), any(), any(), any(), any(), any()) } returns emptyFlow()
            every { getSummary(any(), any(), any()) } returns emptyFlow()
            every { getProviderStats(any(), any(), any()) } returns emptyFlow()
            every { getModelStats(any(), any(), any()) } returns emptyFlow()
            every { getModelProviderCostStats(any(), any(), any()) } returns emptyFlow()
            every { getCallsCount(any(), any(), any(), any(), any()) } returns emptyFlow()
            every { getRecentCalls(any(), any(), any(), any(), any(), any(), any()) } returns emptyFlow()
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
        definitionExecutionContextFactory = mockk()
    )
}
