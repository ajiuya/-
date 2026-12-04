package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.command.CompressCommandHandler
import com.aicode.feature.agent.domain.command.GoalCommandHandler
import com.aicode.feature.agent.domain.command.InitCommandHandler
import com.aicode.feature.agent.domain.command.SlashCommandRegistry
import com.aicode.feature.agent.domain.command.UsageCommandHandler
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.recovery.RecoveryOrigin
import com.aicode.feature.agent.domain.recovery.RecoveryRequest
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryResumeSnapshot
import com.aicode.feature.agent.domain.recovery.RecoveryRun
import com.aicode.feature.agent.domain.recovery.RecoveryStage
import com.aicode.feature.agent.domain.recovery.RecoveryStatus
import com.aicode.feature.agent.domain.skill.Skill
import com.aicode.feature.agent.domain.skill.SkillEntry
import com.aicode.feature.agent.domain.skill.SkillRepository
import com.aicode.feature.agent.domain.skill.SkillScope
import com.aicode.feature.agent.domain.subagent.SubAgentEvent
import com.aicode.feature.agent.domain.subagent.SubAgentEventType
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class AgentRunManagerSlashCommandTest {
    private val dispatcher = StandardTestDispatcher()
    private val fixtures = mutableListOf<SubAgentViewModelQueueFixture>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
    }

    @After
    fun tearDown() {
        try {
            fixtures.forEach { it.close() }
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun manualCompressPersistsTheCommandAndCompactsItsCapturedEditor() = runTest(dispatcher, timeout = 20.seconds) {
        val h = harness()
        val command = h.manager.executeAgentRequestStream("/compress", currentFile = FILE, selectedCode = SELECTION,
            projectRoot = ROOT, targetSessionId = PARENT)
        command.join()
        h.fixture.jobs[PARENT]?.join()
        h.assertUser("/compress")
        h.assertResolution("/compress")
        coVerify(exactly = 1) { h.fixture.workflow.compactSession(PARENT, match {
            it.sessionId == PARENT && it.projectRoot == ROOT && it.currentFile == FILE && it.selectedCode == SELECTION
        }, any(), any()) }
        verify(exactly = 0) { h.fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun manualUsageAcceptsLeadingWhitespaceAndPersistsTheUntrimmedRequest() = runTest(dispatcher, timeout = 20.seconds) {
        val h = harness()
        val raw = " \t\n/usage  "
        h.submit(raw).join()
        h.assertUser(raw)
        h.assertUsage(PARENT)
        h.assertResolution(raw)
        verify(exactly = 0) { h.fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun manualInitSubstitutesArgumentsAndDelegatesExactlyOneWorkflow() = runTest(dispatcher, timeout = 20.seconds) {
        val h = harness(initBody = "Initialize \$ARGUMENTS")
        h.manager.executeAgentRequestStream("/init  project rules  ", currentFile = FILE, selectedCode = SELECTION,
            projectRoot = ROOT, targetSessionId = PARENT).join()
        h.assertUser("/init  project rules  ", delegated = "Initialize project rules")
        val turn = h.assertWorkflow("Initialize project rules")
        assertEquals(FILE, turn.context.currentFile)
        assertEquals(SELECTION, turn.context.selectedCode)
        h.assertPayload("Initialize project rules", auto = true)
        h.assertNoLocalEffects("/init  project rules  ")
    }

    @Test
    fun manualSkillSubstitutesArgumentsAndPreservesTheOriginalCommand() = runTest(dispatcher, timeout = 20.seconds) {
        val h = harness(skillBody = "Review \$ARGUMENTS")
        h.manager.executeAgentRequestStream("/review  source files  ", currentFile = FILE, selectedCode = SELECTION,
            projectRoot = ROOT, targetSessionId = PARENT).join()
        h.assertUser("/review  source files  ", delegated = "Review source files")
        val turn = h.assertWorkflow("Review source files")
        assertEquals(FILE, turn.context.currentFile)
        assertEquals(SELECTION, turn.context.selectedCode)
        h.assertPayload("Review source files", auto = true)
        h.assertNoLocalEffects("/review  source files  ")
    }

    @Test
    fun manualGoalExecutesTheRealHandlerWithItsArguments() = runTest(dispatcher, timeout = 20.seconds) {
        val h = harness()
        h.submit("/goal clear").join()
        h.assertUser("/goal clear")
        h.assertResolution("/goal clear")
        coVerify(exactly = 1) { h.fixture.sessions.setGoal(PARENT, null, 0, 0) }
        assertTrue(h.persisted.single { it.role == MessageRole.ASSISTANT }.content.contains("已清除当前目标"))
        verify(exactly = 0) { h.fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun automaticAndNonPersistentUsageBodiesEachReachTheWorkflow() = runTest(dispatcher, timeout = 20.seconds) {
        val automatic = harness()
        automatic.manager.executeAgentRequestStream("/usage", projectRoot = ROOT, targetSessionId = PARENT, isAutoTrigger = true).join()
        automatic.assertWorkflow("/usage")
        automatic.assertPayload("/usage", auto = true)
        automatic.assertUser("/usage")
        automatic.assertNoLocalEffects()
        val transient = harness()
        transient.manager.executeAgentRequestStream("/usage", projectRoot = ROOT, targetSessionId = PARENT, persistUserMessage = false).join()
        val turn = transient.assertWorkflow("/usage")
        assertTrue(turn.context.transientInput)
        assertFalse(turn.context.persistInputSnapshot)
        transient.assertPayload("/usage", persist = false)
        assertTrue(transient.persisted.isEmpty())
        transient.assertNoLocalEffects()
    }

    @Test
    fun notificationAndSubInstructionUsageBodiesEachReachTheWorkflow() = runTest(dispatcher, timeout = 20.seconds) {
        val notification = harness()
        val seq = notification.fixture.notifications.enqueue(PARENT, PendingNotification(
            AgentNotificationKind.BACKGROUND_TASK, "terminal", "Finished", NotificationOutcome.COMPLETED))
        notification.manager.executeAgentRequestStream("/usage", projectRoot = ROOT, targetSessionId = PARENT, notificationSeqs = listOf(seq)).join()
        notification.assertWorkflow("/usage")
        notification.assertUser("/usage")
        notification.assertPayload("/usage", seqs = listOf(seq))
        coVerify(exactly = 1) { notification.fixture.persistence.persist(PARENT, MessageRole.USER, "/usage",
            id = any(), recoveryRunId = any(), notificationSeqs = listOf(seq)) }
        notification.assertNoLocalEffects()
        val instruction = harness()
        instruction.manager.executeAgentRequestStream("/usage", projectRoot = ROOT, targetSessionId = PARENT, subAgentInstructionId = "instruction").join()
        instruction.assertWorkflow("/usage")
        instruction.assertUser("/usage")
        instruction.assertPayload("/usage", instruction = "instruction")
        instruction.assertNoLocalEffects()
    }

    @Test
    fun explicitRoutingOptOutKeepsKnownSlashAsTheOriginalUserBody() = runTest(dispatcher, timeout = 20.seconds) {
        val h = harness()
        h.manager.executeAgentRequestStream("/usage", projectRoot = ROOT, targetSessionId = PARENT, allowSlashCommand = false).join()
        h.assertWorkflow("/usage")
        h.assertUser("/usage")
        h.assertPayload("/usage")
        h.assertNoLocalEffects()
    }

    @Test
    fun resumingKnownSlashBuildsAContinuationInsteadOfExecutingUsage() = runTest(dispatcher, timeout = 20.seconds) {
        val h = harness()
        val request = RecoveryRequest("saved", PARENT, 0, Json.encodeToString(h.fixture.projectIdentity), "original-input",
            0, RecoveryStatus.RUNNING, "resumed", 0, 0, 0, 1, 1)
        val run = RecoveryRun("resumed", request.id, PARENT, 0, "owner", RecoveryStatus.RUNNING, 0, 0, 0, 1, 1, null,
            RecoveryResumeSnapshot(RecoveryStage.TEXT, "partial draft", "previous", inputMessageExists = true))
        coEvery { h.fixture.recoveryRepository.request(request.id) } returns request
        coEvery { h.fixture.recoveryRepository.payload(request.id) } returns RecoveryRequestPayload("/usage", ROOT)
        coEvery { h.fixture.recoveryRepository.isCurrent(run.id) } returns true
        h.manager.executeAgentRequestStream("/usage", projectRoot = ROOT, targetSessionId = PARENT, acceptedRecoveryRun = run, resuming = true).join()
        val body = h.turns.single().request
        assertTrue(body.startsWith("The user explicitly confirmed continuing this interrupted request."))
        assertTrue(body.contains("\"/usage\""))
        assertTrue(body.contains("partial draft"))
        val turn = h.assertWorkflow(body, original = "/usage")
        assertTrue(turn.context.requireFreshFileRead)
        assertEquals("resume_resumed", turn.context.inputMessageId)
        h.assertUser("/usage")
        coVerify(exactly = 1) { h.fixture.persistence.persist(PARENT, MessageRole.USER, "/usage", id = "resume_resumed",
            recoveryRunId = run.id, continuationOfMessageId = request.inputMessageId) }
        h.assertNoLocalEffects()
    }

    @Test
    fun spawnedUsagePassesRealParentAndChildGenerationFencesAndRunsOnce() = runTest(dispatcher, timeout = 20.seconds) {
        val h = harness()
        h.fixture.sessionRows[PARENT] = h.fixture.sessionRows.getValue(PARENT).copy(executionGeneration = 7)
        val event = SubAgentEvent(CHILD, PARENT, SubAgentEventType.SPAWNED, "/usage",
            generation = h.fixture.sessionRows.getValue(CHILD).executionGeneration,
            parentGeneration = h.fixture.sessionRows.getValue(PARENT).executionGeneration)
        h.fixture.events.emit(event)
        h.starts.receive().owner.join()
        val turn = h.assertWorkflow("/usage", session = CHILD)
        assertTrue(turn.context.isSubagent)
        h.assertUser("/usage", CHILD)
        h.assertPayload("/usage", session = CHILD, origin = RecoveryOrigin.NOTIFICATION)
        coVerify(exactly = 1) { h.fixture.journal.record(match {
            it.type == SubAgentEventType.STARTED && it.subSessionId == CHILD && it.parentGeneration == 7L
        }, any()) }
        h.assertNoLocalEffects()
    }

    @Test
    fun initBodiesStartingWithUsageOrGoalAreNotParsedAgain() = runTest(dispatcher, timeout = 20.seconds) {
        for (body in listOf("/usage", "/goal replace goal")) {
            val h = harness(initBody = body)
            h.fixture.sessionRows[PARENT] = h.fixture.sessionRows.getValue(PARENT).copy(goal = "existing goal", goalStatus = "PAUSED")
            h.submit("/init").join()
            assertEquals("existing goal", h.assertWorkflow(body).context.goal)
            h.assertUser("/init", delegated = body)
            h.assertPayload(body, auto = true)
            h.assertNoLocalEffects("/init")
        }
    }

    @Test
    fun skillBodiesStartingWithUsageOrGoalAreNotParsedAgain() = runTest(dispatcher, timeout = 20.seconds) {
        for ((body, command, expected) in listOf(Triple("/usage", "/review", "/usage"),
            Triple("/goal \$ARGUMENTS", "/review replacement", "/goal replacement"))) {
            val h = harness(skillBody = body)
            h.fixture.sessionRows[PARENT] = h.fixture.sessionRows.getValue(PARENT).copy(goal = "existing goal", goalStatus = "PAUSED")
            h.submit(command).join()
            assertEquals("existing goal", h.assertWorkflow(expected).context.goal)
            h.assertUser(command, delegated = expected)
            h.assertPayload(expected, auto = true)
            h.assertNoLocalEffects(command)
        }
    }

    @Test
    fun unknownSlashAbsolutePathAndUsageWithArgumentsFallBackWithoutLosingInput() = runTest(dispatcher, timeout = 20.seconds) {
        for (raw in listOf("/unknown arg", "/work/src/Main.kt", "/usage extra")) {
            val h = harness()
            val model = "$raw\nattachment manifest"
            h.manager.executeAgentRequestStream(raw, modelRequest = model, projectRoot = ROOT, targetSessionId = PARENT).join()
            h.assertWorkflow(model, original = raw)
            h.assertUser(raw)
            h.assertPayload(raw, model = model)
            h.assertNoLocalEffects(raw)
        }
    }

    @Test
    fun busyCompressAndFollowingRequestDrainOnceInTheirOriginalOrder() = runTest(dispatcher, timeout = 20.seconds) {
        val h = harness()
        val releaseBusy = CompletableDeferred<Unit>().also { h.holds["busy"] = it }
        val busy = h.submit("busy")
        h.starts.receive()
        val compressAccepted = CompletableDeferred<String?>()
        val afterAccepted = CompletableDeferred<String?>()
        val compactStarted = CompletableDeferred<Job>()
        val releaseCompact = CompletableDeferred<Unit>()
        coEvery { h.fixture.workflow.compactSession(any(), any(), any(), any()) } coAnswers {
            h.order += "compact"
            compactStarted.complete(requireNotNull(currentCoroutineContext()[Job]))
            releaseCompact.await()
            true
        }
        h.manager.enqueueAgentRequest("/compress", projectRoot = ROOT, targetSessionId = PARENT, onAcceptance = { compressAccepted.complete(it) })
        assertEquals(PARENT, compressAccepted.await())
        h.manager.enqueueAgentRequest("after", projectRoot = ROOT, targetSessionId = PARENT, onAcceptance = { afterAccepted.complete(it) })
        assertEquals(PARENT, afterAccepted.await())
        assertEquals(listOf("/compress", "after"), h.manager.queuedRequests.value[PARENT]?.map { it.request })
        releaseBusy.complete(Unit)
        busy.join()
        val compactOwner = compactStarted.await()
        assertEquals(listOf("busy", "/compress"), h.persisted.filter { it.role == MessageRole.USER }.map { it.content })
        assertEquals(listOf("after"), h.manager.queuedRequests.value[PARENT]?.map { it.request })
        assertEquals(listOf("workflow:busy", "compact"), h.order)
        releaseCompact.complete(Unit)
        compactOwner.join()
        h.starts.receive().owner.join()
        assertEquals(listOf("workflow:busy", "compact", "workflow:after"), h.order)
        assertEquals(listOf("busy", "/compress", "after"), h.persisted.filter { it.role == MessageRole.USER }.map { it.content })
        assertTrue(h.manager.queuedRequests.value[PARENT].isNullOrEmpty())
        verify(exactly = 2) { h.fixture.workflow.executeEvents(any(), any(), any()) }
        coVerify(exactly = 1) { h.fixture.workflow.compactSession(PARENT, any(), any(), any()) }
        for (raw in listOf("busy", "/compress", "after")) h.assertPayload(raw)
        h.assertResolution("/compress")
    }

    @Test
    fun nullTargetSelectsOrCreatesALegalSessionAndStillExecutesUsage() = runTest(dispatcher, timeout = 20.seconds) {
        for (create in listOf(false, true)) {
            val h = harness()
            val row = h.fixture.sessionRows.getValue(PARENT).copy(id = if (create) "created" else PARENT)
            coEvery { h.fixture.sessions.getFirstSessionOfWorkspace(ROOT) } returns if (create) null else row
            every { h.fixture.sessions.newSessionEntity(ROOT, any(), any(), any()) } returns row
            coEvery { h.fixture.sessions.upsertSession(any()) } coAnswers {
                val saved = firstArg<ChatSessionEntity>()
                h.fixture.sessionRows[saved.id] = saved
            }
            val receipts = mutableListOf<String?>()
            h.manager.executeAgentRequestStream("/usage", projectRoot = ROOT, targetSessionId = null) { receipts += it }.join()
            assertEquals(listOf(row.id), receipts)
            h.assertUser("/usage", row.id)
            h.assertUsage(row.id)
            h.assertResolution("/usage")
            coVerify(exactly = 1) { h.fixture.sessions.getFirstSessionOfWorkspace(ROOT) }
            coVerify(exactly = if (create) 1 else 0) { h.fixture.sessions.upsertSession(row) }
            verify(exactly = 0) { h.fixture.workflow.executeEvents(any(), any(), any()) }
        }
    }

    private suspend fun harness(initBody: String = "Initialize project", skillBody: String? = null): Harness =
        Harness(initBody, skillBody).also { it.registry.refresh(); dispatcher.scheduler.runCurrent() }

    private inner class Harness(initBody: String, skillBody: String?) {
        val turns = mutableListOf<Turn>()
        val starts = Channel<Turn>(Channel.UNLIMITED)
        val persisted = mutableListOf<Persisted>()
        val holds = mutableMapOf<String, CompletableDeferred<Unit>>()
        val order = mutableListOf<String>()
        val skills = mockk<SkillRepository>(relaxed = true)
        val prompts = mockk<SystemPromptProvider>()
        lateinit var registry: SlashCommandRegistry
        val fixture: SubAgentViewModelQueueFixture
        val manager get() = fixture.manager

        init {
            every { prompts.resolvePrompt(InitCommandHandler.PROMPT_NAME) } returns initBody
            every { skills.sourceIdentity() } returns "slash-fixture"
            every { skills.checkSourceIdentity(any()) } returns Unit
            val entries = skillBody?.let { listOf(SkillEntry(Skill(name = "review", description = "Review sources", instructions = it), SkillScope.GLOBAL)) }.orEmpty()
            coEvery { skills.readDefinitionSnapshot(any(), any()) } returns SkillRepository.DefinitionSnapshot("slash-fixture", entries, emptySet())
            fixture = SubAgentViewModelQueueFixture(ApplicationProvider.getApplicationContext<Context>(), runtimeContext = dispatcher,
                dependencyOverrides = { dependencies ->
                    registry = spyk(SlashCommandRegistry(setOf(CompressCommandHandler(), UsageCommandHandler(), InitCommandHandler(prompts), GoalCommandHandler()),
                        skills, dependencies.context, dependencies.workspaceExecutionContextFactory))
                    spyk(dependencies).also { injected -> every { injected.slashCommandRegistry } returns registry }
                }).also { fixtures += it }
            every { fixture.agentDefinitions.findIncludingDisabled(any()) } returns null
            every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
                val context = secondArg<AgentContext>()
                val turn = Turn(firstArg(), context, fixture.jobs.getValue(requireNotNull(context.sessionId)))
                turns += turn
                order += "workflow:${turn.request}"
                flow { starts.send(turn); holds[turn.request]?.await() }
            }
            coEvery { fixture.workflow.compactSession(any(), any(), any(), any()) } returns true
            coEvery { fixture.persistence.persist(any(), any(), any(), id = any(), isContextExcluded = any(),
                requireSession = any(), recoveryRunId = any(), continuationOfMessageId = any(), notificationSeqs = any()) } coAnswers {
                persisted += Persisted(firstArg(), secondArg(), thirdArg())
            }
        }

        fun submit(request: String): Job = manager.executeAgentRequestStream(request, projectRoot = ROOT, targetSessionId = PARENT)

        fun assertUser(raw: String, session: String = PARENT, delegated: String? = null) {
            assertEquals(listOfNotNull(raw, delegated).map { Persisted(session, MessageRole.USER, it) }, persisted.filter { it.role == MessageRole.USER })
        }

        fun assertUsage(session: String) {
            val usage = persisted.single { it.role == MessageRole.ASSISTANT }
            assertEquals(session, usage.session)
            assertTrue(usage.content.startsWith("| 项目 | 今日 | 累计 |"))
            coVerify(exactly = 1) { fixture.persistence.persist(session, MessageRole.ASSISTANT, usage.content, id = any(), isContextExcluded = true) }
        }

        fun assertWorkflow(body: String, original: String = body, session: String = PARENT): Turn {
            val turn = turns.single()
            assertEquals(body, turn.request)
            assertEquals(original, turn.context.originalUserRequest)
            assertEquals(session, turn.context.sessionId)
            assertEquals(ROOT, turn.context.projectRoot)
            verify(exactly = 1) { fixture.workflow.executeEvents(any(), any(), any()) }
            return turn
        }

        fun assertPayload(raw: String, model: String = raw, auto: Boolean = false, persist: Boolean = true,
            instruction: String? = null, seqs: List<Long> = emptyList(), session: String = PARENT, origin: RecoveryOrigin? = null) {
            coVerify(exactly = 1) { fixture.recoveryRepository.enqueue(session, match {
                it.request == raw && it.modelRequest == model && it.projectRoot == ROOT && it.isAutoTrigger == auto &&
                    it.persistUserMessage == persist && it.subAgentInstructionId == instruction && it.notificationSeqs == seqs &&
                    (origin == null || it.origin == origin)
            }, any(), any(), any()) }
        }

        fun assertResolution(vararg commands: String) {
            verify(exactly = commands.size) { registry.resolve(any()) }
            commands.forEach { raw -> verify(exactly = 1) { registry.resolve(raw) } }
        }

        fun assertNoLocalEffects(vararg resolved: String) {
            assertResolution(*resolved)
            assertTrue(persisted.none { it.role == MessageRole.ASSISTANT })
            coVerify(exactly = 0) { fixture.workflow.compactSession(any(), any(), any(), any()) }
            coVerify(exactly = 0) { fixture.sessions.setGoal(any(), any(), any(), any()) }
            coVerify(exactly = 0) { fixture.sessions.updateGoalStatus(any(), any()) }
        }
    }

    private data class Turn(val request: String, val context: AgentContext, val owner: Job)
    private data class Persisted(val session: String, val role: MessageRole, val content: String)

    private companion object {
        const val ROOT = "/work"
        const val FILE = "/work/src/Original.kt"
        const val SELECTION = "original selection"
    }
}
