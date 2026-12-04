package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.dao.AgentRecoveryDao
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.CheckpointEntity
import com.aicode.feature.agent.domain.checkpoint.CheckpointRestoreResult
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.memory.ProjectMemoryCapture
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.domain.subagent.SubAgentInteractionJournal
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.agent.presentation.component.RewindOption
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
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
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class RewindRuntimeContextTest {
    private val dispatcher = StandardTestDispatcher()
    private val releases = mutableListOf<CompletableDeferred<Unit>>()
    private lateinit var database: AgentDatabase
    private lateinit var recovery: RecoveryRepository
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private var beforeInvalidation: (suspend () -> Unit)? = null
    private val recoveryDao get() = database.agentRecoveryDao()

    @Before
    fun setUp() = runBlocking {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AgentDatabase::class.java).allowMainThreadQueries().build()
        val storage = recoveryDao
        recovery = RecoveryRepository(object : AgentRecoveryDao by storage {
            override suspend fun invalidateRecoverySession(sessionId: String, reason: String, generationBump: Boolean, now: Long): Boolean {
                beforeInvalidation?.invoke()
                return storage.invalidateRecoverySession(sessionId, reason, generationBump, now)
            }
        })
        fixture = SubAgentViewModelQueueFixture(context, recovery = recovery, runtimeContext = dispatcher, configureBeforeStart = {
            coEvery { chatSessions.getById(any()) } coAnswers { database.chatSessionDao().getById(firstArg()) }
            coEvery { sessions.getSessionById(any()) } coAnswers { database.chatSessionDao().getById(firstArg()) }
        })
        database.chatSessionDao().upsertAll(fixture.sessionRows.values.toList())
        recovery.initialize()
        dispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() = runTest(dispatcher, timeout = 15.seconds) {
        try {
            releases.forEach { it.complete(Unit) }
            if (::fixture.isInitialized) {
                fixture.closeUi()
                fixture.closeProcessOwner().join()
            }
            dispatcher.scheduler.runCurrent()
        } finally {
            if (::database.isInitialized) database.close()
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun rewindReservesBeforeItsFirstSuspensionAndJoinsEveryCommandOwnerBeforeTruncation() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(PARENT, hasCheckpoint = false)
        val release = CompletableDeferred<Unit>()
        val cleaning = mutableSetOf<String>()
        fun owner(label: String): Job = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally {
                withContext(NonCancellable) { cleaning += label; release.await() }
            }
        }
        val owners = listOf("run", "command", "compaction", "local", "admission").associateWith(::owner)
        fixture.jobs[PARENT] = owners.getValue("run")
        @Suppress("UNCHECKED_CAST")
        fun <T> state(name: String): T = com.aicode.feature.agent.presentation.runtime.AgentRunManager::class.java
            .getDeclaredField(name).apply { isAccessible = true }.get(fixture.manager) as T
        state<MutableMap<String, Job>>("commandOwners")[PARENT] = owners.getValue("command")
        state<MutableMap<String, Job>>("compressionCommandOwners")[PARENT] = owners.getValue("compaction")
        state<MutableMap<String, MutableSet<Job>>>("localCommandJobs")[PARENT] = mutableSetOf(owners.getValue("local"))
        state<MutableMap<String, Job>>("admissionOwners")[PARENT] = owners.getValue("admission")
        val rewind = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.manager.rewind(PARENT, MESSAGE, RewindOption.RESTORE_CONVERSATION)
        }
        assertTrue(PARENT in fixture.manager.stoppingSessions.value)
        runCurrent()
        assertEquals(owners.keys, cleaning)
        assertFalse(rewind.isCompleted)
        assertNull(fixture.manager.rewind(PARENT, MESSAGE, RewindOption.RESTORE_CONVERSATION))
        coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }
        val rejected = fixture.manager.executeAgentRequestStream("must not dispatch", projectRoot = "/work", targetSessionId = PARENT)
        assertTrue(rejected.isCancelled)
        release.complete(Unit)
        assertEquals(PROMPT, requireNotNull(rewind.await()).fillPrompt)
        assertTrue(owners.values.all { it.isCompleted })
        assertFalse(PARENT in fixture.manager.stoppingSessions.value)
        coVerify(exactly = 1) { fixture.persistence.rewindConversation(PARENT, TIMESTAMP) }
    }

    @Test
    fun codeAndConversationRestoreUsesSessionAgentOwnerAndFinishesCodeBeforeConversation() = runTest(dispatcher, timeout = 15.seconds) {
        assertCodeRestore(PARENT, RewindOption.RESTORE_CODE_AND_CONVERSATION)
    }

    @Test
    fun codeOnlyRestoreUsesChildSessionAgentOwnerWithoutRewindingConversation() = runTest(dispatcher, timeout = 15.seconds) {
        assertCodeRestore(CHILD, RewindOption.RESTORE_CODE)
    }

    @Test
    fun everyOptionWithoutCheckpointSkipsExecutionFreezeAndCodeRestoration() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(PARENT, hasCheckpoint = false)
        coEvery { fixture.executionFactory.freeze(any(), any(), any()) } throws LocalRuntimeAuthorizationRequired()

        for (option in RewindOption.entries) {
            val result = requireNotNull(fixture.manager.rewind(PARENT, MESSAGE, option))
            assertEquals(if (option == RewindOption.RESTORE_CODE) null else PROMPT, result.fillPrompt)
            assertTrue(result.attachments.isEmpty())
            assertTrue(result.conflicts.isEmpty())
        }

        coVerify(exactly = 0) { fixture.executionFactory.freeze(any(), any(), any()) }
        coVerify(exactly = 0) { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(any(), any()) }
        coVerify(exactly = 2) { fixture.persistence.rewindConversation(PARENT, TIMESTAMP) }
        assertFalse(PARENT in fixture.stopping)
    }

    @Test
    fun restoreFailureOrCancellationNeverRewindsConversationAndClearsStoppingState() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(PARENT)
        val execution = installExecution(PARENT)
        for (failure in listOf(IOException("Restore failed"), CancellationException("Restore cancelled"))) {
            coEvery { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(PARENT, CHECKPOINT) } coAnswers {
                assertSame(execution, currentCoroutineContext()[WorkspaceExecutionContext])
                assertSame(execution, WorkspaceExecutionContext.current())
                throw failure
            }

            val outcome = runCatching { fixture.manager.rewind(PARENT, MESSAGE, RewindOption.RESTORE_CODE_AND_CONVERSATION) }

            assertTrue(failure.javaClass.isInstance(outcome.exceptionOrNull()))
            assertEquals(failure.message, outcome.exceptionOrNull()?.message)
            assertFalse(PARENT in fixture.stopping)
            assertNull(WorkspaceExecutionContext.current())
        }
        coVerify(exactly = 2) { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(PARENT, CHECKPOINT) }
        coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }
    }

    @Test
    fun executionFreezeCallbackRejectsSourceThatChangedAndReturnedToOriginalMode() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(PARENT)
        coEvery { fixture.executionFactory.freeze(any(), any(), any()) } coAnswers {
            assertEquals(RuntimeOwner(RuntimeOwnerKind.AGENT, PARENT), secondArg<RuntimeOwner?>())
            val checkSource = requireNotNull(thirdArg<(() -> Unit)?>())
            checkSource()
            switchSourceAwayAndBack()
            checkSource()
            error("Source callback accepted a changed execution source")
        }

        val outcome = runCatching { fixture.manager.rewind(PARENT, MESSAGE, RewindOption.RESTORE_CODE_AND_CONVERSATION) }

        assertTrue(outcome.exceptionOrNull() is CancellationException)
        coVerify(exactly = 1) { fixture.executionFactory.freeze(any(), any(), any()) }
        coVerify(exactly = 0) { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(any(), any()) }
        coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }
        assertFalse(PARENT in fixture.stopping)
    }

    @Test
    fun sourceChangeDuringCodeRestorationPreventsConversationRewind() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(PARENT)
        val execution = installExecution(PARENT)
        coEvery { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(PARENT, CHECKPOINT) } coAnswers {
            assertSame(execution, currentCoroutineContext()[WorkspaceExecutionContext])
            assertSame(execution, WorkspaceExecutionContext.current())
            switchSourceAwayAndBack()
            CheckpointRestoreResult(1, emptyList())
        }

        val outcome = runCatching { fixture.manager.rewind(PARENT, MESSAGE, RewindOption.RESTORE_CODE_AND_CONVERSATION) }

        assertTrue(outcome.exceptionOrNull() is CancellationException)
        coVerify(exactly = 1) { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(PARENT, CHECKPOINT) }
        coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }
        assertFalse(PARENT in fixture.stopping)
        assertNull(WorkspaceExecutionContext.current())
    }

    @Test
    fun everyRewindOptionUsesTheGenerationProducedByItsOwnInvalidation() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(PARENT)
        installExecution(PARENT)
        coEvery { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(PARENT, CHECKPOINT) } returns
            CheckpointRestoreResult(1, emptyList())

        for (option in RewindOption.entries) {
            val generation = requireNotNull(recoveryDao.sessionGate(PARENT)).executionGeneration
            val result = requireNotNull(fixture.manager.rewind(PARENT, MESSAGE, option))
            assertEquals(generation + 1, recoveryDao.sessionGate(PARENT)?.executionGeneration)
            assertEquals("rewind", recoveryDao.sessionGate(PARENT)?.autoDispatchBlockedReason)
            assertEquals(if (option == RewindOption.RESTORE_CODE) null else PROMPT, result.fillPrompt)
            assertTrue(result.conflicts.isEmpty())
            assertFalse(PARENT in fixture.stopping)
        }
        coVerify(exactly = 2) { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(PARENT, CHECKPOINT) }
        coVerify(exactly = 2) { fixture.persistence.rewindConversation(PARENT, TIMESTAMP) }
    }

    @Test
    fun externalGenerationChangeDuringOwnerCleanupRejectsEveryRewindOption() = runTest(dispatcher, timeout = 15.seconds) {
        assertOwnerWaitRejects {
            assertEquals(1, recoveryDao.updateSessionGate(PARENT, "external", 1))
        }
    }

    @Test
    fun sourceChangeDuringOwnerCleanupRejectsEveryRewindOption() = runTest(dispatcher, timeout = 15.seconds) {
        assertOwnerWaitRejects { switchSourceAwayAndBack() }
    }

    @Test
    fun externalGenerationChangeDuringInvalidationIsNotAdoptedAsTheRewindGeneration() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(PARENT)
        beforeInvalidation = { assertEquals(1, recoveryDao.updateSessionGate(PARENT, "external", 1)) }

        for (option in RewindOption.entries) {
            val generation = requireNotNull(recoveryDao.sessionGate(PARENT)).executionGeneration
            val outcome = runCatching { fixture.manager.rewind(PARENT, MESSAGE, option) }
            assertTrue(outcome.exceptionOrNull() is CancellationException)
            assertEquals(generation + 2, recoveryDao.sessionGate(PARENT)?.executionGeneration)
            assertFalse(PARENT in fixture.stopping)
        }
        coVerify(exactly = 0) { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(any(), any()) }
        coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }
    }

    @Test
    fun externalGenerationChangeDuringCodeRestorationRejectsBothCodeOptions() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(PARENT)
        installExecution(PARENT)
        coEvery { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(PARENT, CHECKPOINT) } coAnswers {
            assertEquals(1, recoveryDao.updateSessionGate(PARENT, "external", 1))
            CheckpointRestoreResult(1, emptyList())
        }

        for (option in RewindOption.entries.filter { it != RewindOption.RESTORE_CONVERSATION }) {
            val outcome = runCatching { fixture.manager.rewind(PARENT, MESSAGE, option) }
            assertTrue(outcome.exceptionOrNull() is CancellationException)
            assertFalse(PARENT in fixture.stopping)
        }
        coVerify(exactly = 2) { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(PARENT, CHECKPOINT) }
        coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }
    }

    @Test
    fun enqueueDuringOldOwnerAuditWaitsForNewGenerationAndOnlyNewRequestRunsOnce() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(CHILD, hasCheckpoint = false)
        val auditEntered = CompletableDeferred<Unit>()
        val auditFinished = CompletableDeferred<Unit>()
        val releaseAudit = releaseGate()
        val oldStarted = CompletableDeferred<Unit>()
        val newStarted = CompletableDeferred<Job>()
        val releaseNew = releaseGate()
        val executions = mutableListOf<String>()
        val journal = SubAgentInteractionJournal(database, AgentNotificationCenter(database.agentNotificationDao()))
        coEvery { fixture.journal.record(any(), any()) } coAnswers {
            val event = firstArg<SubAgentEvent>()
            if (event.type == SubAgentEventType.STOPPED) {
                auditEntered.complete(Unit)
                releaseAudit.await()
            }
            journal.record(event, secondArg<(suspend () -> Boolean)?>()).also {
                if (event.type == SubAgentEventType.STOPPED) auditFinished.complete(Unit)
            }
        }
        beforeInvalidation = { assertTrue(auditFinished.isCompleted) }
        every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
            val request = firstArg<String>()
            flow {
                executions += request
                if (request == "old turn") {
                    oldStarted.complete(Unit)
                    awaitCancellation()
                } else {
                    assertEquals("new turn", request)
                    newStarted.complete(fixture.jobs.getValue(CHILD))
                    releaseNew.await()
                    emit(AgentEvent.Completed)
                }
            }
        }
        val oldOwner = fixture.manager.executeAgentRequestStream("old turn", projectRoot = "/work", targetSessionId = CHILD)
        oldStarted.await()
        val oldRequest = recoveryDao.requestsForSession(CHILD).single()
        val oldRunId = requireNotNull(oldRequest.activeRunId)
        val step = requireNotNull(recovery.beginStep(oldRunId))
        assertTrue(recovery.commitAssistant(oldRunId, step, AgentMessageEntity(
            id = "old-assistant", sessionId = CHILD, role = MessageRole.ASSISTANT.name, content = "",
            toolCallsJson = Json.encodeToString(listOf(ToolCall("old-tool", "readFile", emptyMap()))), timestamp = TIMESTAMP + 1
        )))
        assertTrue(recovery.markToolStarted(oldRunId, "old-tool"))
        val rewind = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.manager.rewind(CHILD, MESSAGE, RewindOption.RESTORE_CONVERSATION)
        }
        auditEntered.await()
        val receipts = mutableListOf<String?>()
        val accepted = CompletableDeferred<String?>()
        fixture.manager.enqueueAgentRequest("new turn", projectRoot = "/work", targetSessionId = CHILD,
            onAcceptance = { receipts += it; accepted.complete(it) })
        runCurrent()
        assertFalse(oldOwner.isCompleted)
        assertFalse(rewind.isCompleted)
        assertTrue(receipts.isEmpty())
        assertEquals(0L, recoveryDao.sessionGate(CHILD)?.executionGeneration)
        assertEquals(listOf(oldRequest), recoveryDao.requestsForSession(CHILD))
        coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }

        releaseAudit.complete(Unit)
        assertEquals(PROMPT, requireNotNull(rewind.await()).fillPrompt)
        assertTrue(oldOwner.isCompleted)
        assertEquals(CHILD, accepted.await())
        val newOwner = newStarted.await()
        releaseNew.complete(Unit)
        newOwner.join()
        runCurrent()
        assertEquals(listOf(CHILD), receipts)
        assertEquals(listOf("old turn", "new turn"), executions)
        val requests = recoveryDao.requestsForSession(CHILD)
        assertEquals(2, requests.size)
        assertEquals("ABANDONED", recoveryDao.requestRow(oldRequest.id)?.status)
        val newRequest = requests.single { it.id != oldRequest.id }
        assertEquals(1L, newRequest.generation)
        assertEquals("COMPLETED", newRequest.status)
        assertEquals(1, recoveryDao.runsForRequest(oldRequest.id).size)
        assertEquals(1, recoveryDao.runsForRequest(newRequest.id).size)
        assertFalse(recovery.isCurrent(oldRunId))
        assertEquals("UNKNOWN", recoveryDao.toolRow(oldRunId, "old-tool")?.status)
        val stopped = requireNotNull(database.subAgentInteractionDao().getById("terminal-$oldRunId"))
        assertEquals(SubAgentEventType.STOPPED.name, stopped.kind)
        assertEquals(0L, stopped.generation)
        assertFalse(CHILD in fixture.stopping)
        coVerify(exactly = 1) { fixture.persistence.rewindConversation(CHILD, TIMESTAMP) }
    }

    @Test
    fun enqueueAtFirstRewindSuspensionWaitsUntilInvalidationCommits() = runTest(dispatcher, timeout = 15.seconds) {
        prepareTarget(PARENT, hasCheckpoint = false)
        val fenceRead = CompletableDeferred<Unit>()
        val releaseFence = releaseGate()
        val invalidationEntered = CompletableDeferred<Unit>()
        val releaseInvalidation = releaseGate()
        var firstRead = true
        coEvery { fixture.chatSessions.getById(PARENT) } coAnswers {
            if (firstRead) {
                firstRead = false
                fenceRead.complete(Unit)
                releaseFence.await()
            }
            database.chatSessionDao().getById(PARENT)
        }
        beforeInvalidation = {
            invalidationEntered.complete(Unit)
            releaseInvalidation.await()
        }
        val rewind = async(start = CoroutineStart.UNDISPATCHED) {
            fixture.manager.rewind(PARENT, MESSAGE, RewindOption.RESTORE_CONVERSATION)
        }
        fenceRead.await()
        val receipts = mutableListOf<String?>()
        val accepted = CompletableDeferred<String?>()
        val started = CompletableDeferred<Job>()
        val releaseTurn = releaseGate()
        every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
            flow {
                started.complete(fixture.jobs.getValue(PARENT))
                releaseTurn.await()
                emit(AgentEvent.Completed)
            }
        }
        fixture.manager.enqueueAgentRequest("new turn", projectRoot = "/work", targetSessionId = PARENT,
            onAcceptance = { receipts += it; accepted.complete(it) })
        runCurrent()
        assertTrue(receipts.isEmpty())
        assertTrue(recoveryDao.requestsForSession(PARENT).isEmpty())
        releaseFence.complete(Unit)
        invalidationEntered.await()
        runCurrent()
        assertTrue(receipts.isEmpty())
        assertEquals(0L, recoveryDao.sessionGate(PARENT)?.executionGeneration)
        assertTrue(recoveryDao.requestsForSession(PARENT).isEmpty())
        releaseInvalidation.complete(Unit)
        assertEquals(PROMPT, requireNotNull(rewind.await()).fillPrompt)
        assertEquals(PARENT, accepted.await())
        val owner = started.await()
        releaseTurn.complete(Unit)
        owner.join()
        runCurrent()
        assertEquals(listOf(PARENT), receipts)
        val request = recoveryDao.requestsForSession(PARENT).single()
        assertEquals(1L, request.generation)
        assertEquals("COMPLETED", request.status)
        assertEquals(1, recoveryDao.runsForRequest(request.id).size)
    }

    @Test
    fun enqueueDuringRestoreFailureIsRejectedBeforeAcceptance() = runTest(dispatcher, timeout = 15.seconds) {
        for (failure in listOf(IOException("Restore failed"), CancellationException("Restore cancelled"))) {
            assertRestoreAdmission(failure)
        }
        coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }
    }

    @Test
    fun enqueueDuringSuccessfulRestoreIsAcceptedAndDispatchedOnlyOnceAfterRewind() = runTest(dispatcher, timeout = 15.seconds) {
        assertRestoreAdmission(null)
        coVerify(exactly = 1) { fixture.persistence.rewindConversation(PARENT, TIMESTAMP) }
    }

    private suspend fun TestScope.assertRestoreAdmission(failure: Exception?) {
        prepareTarget(PARENT)
        installExecution(PARENT)
        val generation = requireNotNull(recoveryDao.sessionGate(PARENT)).executionGeneration
        val restoring = CompletableDeferred<Unit>()
        val releaseRestore = releaseGate()
        coEvery { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(PARENT, CHECKPOINT) } coAnswers {
            restoring.complete(Unit)
            releaseRestore.await()
            if (failure != null) throw failure
            CheckpointRestoreResult(1, emptyList())
        }
        val rewind = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { fixture.manager.rewind(PARENT, MESSAGE, RewindOption.RESTORE_CODE_AND_CONVERSATION) }
        }
        restoring.await()
        val receipts = mutableListOf<String?>()
        val accepted = CompletableDeferred<String?>()
        val started = CompletableDeferred<Job>()
        val releaseTurn = releaseGate()
        every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
            flow {
                started.complete(fixture.jobs.getValue(PARENT))
                releaseTurn.await()
                emit(AgentEvent.Completed)
            }
        }
        fixture.manager.enqueueAgentRequest("after restore", projectRoot = "/work", targetSessionId = PARENT,
            onAcceptance = { receipts += it; accepted.complete(it) })
        runCurrent()
        assertTrue(receipts.isEmpty())
        assertFalse(started.isCompleted)
        assertEquals(generation + 1, recoveryDao.sessionGate(PARENT)?.executionGeneration)
        assertTrue(recoveryDao.requestsForSession(PARENT).isEmpty())
        releaseRestore.complete(Unit)
        val outcome = rewind.await()
        if (failure != null) {
            val actual = requireNotNull(outcome.exceptionOrNull())
            assertEquals(failure.javaClass, actual.javaClass)
            assertEquals(failure.message, actual.message)
            assertTrue(generateSequence(actual) { it.cause }.any { it === failure })
            assertNull(accepted.await())
            assertEquals(listOf<String?>(null), receipts)
            assertFalse(started.isCompleted)
            assertTrue(recoveryDao.requestsForSession(PARENT).isEmpty())
        } else {
            assertEquals(PROMPT, requireNotNull(outcome.getOrThrow()).fillPrompt)
            assertEquals(PARENT, accepted.await())
            val owner = started.await()
            releaseTurn.complete(Unit)
            owner.join()
            runCurrent()
            assertEquals(listOf(PARENT), receipts)
            val request = recoveryDao.requestsForSession(PARENT).single()
            assertEquals(generation + 1, request.generation)
            assertEquals("COMPLETED", request.status)
            assertEquals(1, recoveryDao.runsForRequest(request.id).size)
        }
        assertFalse(PARENT in fixture.stopping)
    }

    private suspend fun TestScope.assertOwnerWaitRejects(change: suspend () -> Unit) {
        prepareTarget(PARENT)
        for (option in RewindOption.entries) {
            val fenceRead = CompletableDeferred<Unit>()
            val cleaning = CompletableDeferred<Unit>()
            val release = releaseGate()
            coEvery { fixture.chatSessions.getById(PARENT) } coAnswers {
                database.chatSessionDao().getById(PARENT).also { fenceRead.complete(Unit) }
            }
            val owner = backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally {
                    withContext(NonCancellable) { cleaning.complete(Unit); release.await() }
                }
            }
            fixture.jobs[PARENT] = owner
            val rewind = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching { fixture.manager.rewind(PARENT, MESSAGE, option) }
            }
            fenceRead.await()
            cleaning.await()
            assertFalse(rewind.isCompleted)
            val accepted = CompletableDeferred<String?>()
            fixture.manager.enqueueAgentRequest("waiting turn", projectRoot = "/work", targetSessionId = PARENT,
                onAcceptance = { accepted.complete(it) })
            runCurrent()
            assertFalse(accepted.isCompleted)
            change()
            release.complete(Unit)
            assertTrue(rewind.await().exceptionOrNull() is CancellationException)
            assertNull(accepted.await())
            assertTrue(recoveryDao.requestsForSession(PARENT).isEmpty())
            assertTrue(owner.isCompleted)
            assertFalse(PARENT in fixture.stopping)
        }
        coVerify(exactly = 0) { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(any(), any()) }
        coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }
    }

    private fun releaseGate() = CompletableDeferred<Unit>().also { releases += it }

    private fun prepareTarget(sessionId: String, hasCheckpoint: Boolean = true) {
        coEvery { fixture.messages.getMessageById(MESSAGE) } returns AgentMessageEntity(
            id = MESSAGE, sessionId = sessionId, role = MessageRole.USER.name,
            content = PROMPT, timestamp = TIMESTAMP
        )
        coEvery { fixture.dependencies.checkpointDao.getCheckpointBySessionAndMessage(sessionId, MESSAGE) } returns
            if (hasCheckpoint) CheckpointEntity(CHECKPOINT, sessionId, MESSAGE, PROMPT, TIMESTAMP) else null
    }

    private fun installExecution(sessionId: String): WorkspaceExecutionContext {
        val owner = RuntimeOwner(RuntimeOwnerKind.AGENT, sessionId)
        val execution = WorkspaceExecutionContext(
            ExecutionMode.LOCAL_PROOT, "rewind-fixture", fixture.browseFileAccess, null, null, runtimeOwner = owner
        ) {}
        coEvery { fixture.executionFactory.freeze(any(), any(), any()) } coAnswers {
            val capture = requireNotNull(firstArg<ProjectMemoryCapture?>())
            assertEquals(fixture.projectIdentity, capture.identity)
            capture.assertCurrent()
            assertEquals(owner, secondArg<RuntimeOwner?>())
            requireNotNull(thirdArg<(() -> Unit)?>()).invoke()
            execution
        }
        return execution
    }

    private suspend fun assertCodeRestore(sessionId: String, option: RewindOption) {
        prepareTarget(sessionId)
        val execution = installExecution(sessionId)
        var codeRestored = false
        val conflicts = listOf("/work/shared.kt")
        coEvery { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(sessionId, CHECKPOINT) } coAnswers {
            assertSame(execution, currentCoroutineContext()[WorkspaceExecutionContext])
            assertSame(execution, WorkspaceExecutionContext.current())
            assertEquals(RuntimeOwner(RuntimeOwnerKind.AGENT, sessionId), execution.runtimeOwner)
            coVerify(exactly = 0) { fixture.persistence.rewindConversation(any(), any()) }
            codeRestored = true
            CheckpointRestoreResult(1, conflicts)
        }
        coEvery { fixture.persistence.rewindConversation(sessionId, TIMESTAMP) } coAnswers {
            assertTrue(codeRestored)
        }

        val result = requireNotNull(fixture.manager.rewind(sessionId, MESSAGE, option))

        assertTrue(codeRestored)
        assertEquals(conflicts, result.conflicts)
        assertTrue(result.attachments.isEmpty())
        assertEquals(if (option == RewindOption.RESTORE_CODE) null else PROMPT, result.fillPrompt)
        coVerify(exactly = 1) {
            fixture.executionFactory.freeze(any(), RuntimeOwner(RuntimeOwnerKind.AGENT, sessionId), any())
        }
        coVerify(exactly = 1) { fixture.dependencies.checkpointManager.restoreCodeToCheckpoint(sessionId, CHECKPOINT) }
        coVerify(exactly = if (option == RewindOption.RESTORE_CODE) 0 else 1) {
            fixture.persistence.rewindConversation(any(), any())
        }
        assertFalse(sessionId in fixture.stopping)
        assertNull(WorkspaceExecutionContext.current())
    }

    private fun switchSourceAwayAndBack() {
        fixture.executionModeHolder.setMode(ExecutionMode.REMOTE_SSH)
        fixture.executionModeHolder.setMode(ExecutionMode.LOCAL_PROOT)
    }

    private companion object {
        const val MESSAGE = "rewind-target"
        const val CHECKPOINT = "rewind-checkpoint"
        const val PROMPT = "original prompt"
        const val TIMESTAMP = 42L
    }
}
