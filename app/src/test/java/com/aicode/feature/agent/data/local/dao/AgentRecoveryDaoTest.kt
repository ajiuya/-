package com.aicode.feature.agent.data.local.dao

import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRunEntity
import com.aicode.feature.agent.domain.recovery.PendingRecoveryTarget
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryResumeSnapshot
import com.aicode.feature.agent.domain.recovery.RecoveryScope
import com.aicode.feature.agent.domain.recovery.RecoveryStage
import com.aicode.feature.agent.domain.recovery.RecoveryStep
import com.aicode.feature.agent.domain.recovery.RecoveryToolCall
import com.aicode.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentRecoveryDaoTest {
    private val fixture = RecoveryDaoFixture()
    private val dao = fixture.dao
    private val call = ToolCall("call", "Bash", mapOf("command" to JsonPrimitive("printf original")))

    @Test
    fun enqueueKeepsStableInputIdAndMonotonicOrderWithoutCreatingMessages() = runTest {
        val first = fixture.enqueue()
        val second = fixture.enqueue("second")
        val repeated = dao.enqueueRequest(first.copy(inputMessageId = "different-default-id"))

        assertEquals(first, repeated)
        assertEquals("input_request", repeated?.inputMessageId)
        assertEquals(listOf(1L, 2L), listOf(first.queueOrder, second.queueOrder))
        assertTrue(fixture.messages.isEmpty())
    }

    @Test
    fun claimHonorsEnvironmentQueueOrderAndUniqueSessionRun() = runTest {
        fixture.enqueue()
        fixture.enqueue("second")
        assertNull(dao.claimRequest("request", "another-environment", false, "wrong", "owner", 2_000))
        assertNull(dao.claimRequest("second", "local", false, "out-of-order", "owner", 2_000))
        val run = fixture.claim()
        assertEquals(run.id, fixture.requests.getValue("request").activeRunId)
        assertNull(dao.claimRequest("request", "local", true, "duplicate", "owner", 2_000))
        assertNull(dao.claimRequest("second", "local", true, "parallel", "owner", 2_000))
        assertEquals(1, fixture.runs.size)
        assertNull(run.resumeSnapshotJson)
    }

    @Test
    fun confirmedClaimFreezesTypedSnapshotBeforeChangingActiveRunOrPersistingResumeInput() = runTest {
        val old = ready()
        assertTrue(dao.commitRecoveryInput(old.id, "owner", input()))
        val step = checkNotNull(dao.beginRecoveryStep(old.id, "owner", 3_000))
        assertTrue(dao.saveRecoveryDraft(old.id, "owner", step, "Uncommitted visible tail", 4_000, 500, 32_768))
        assertTrue(dao.declareRecoveryTools(old.id, "owner", step, listOf(RecoveryToolCall("half", "Bash")), 4_000))
        dao.initializeRecovery("restarted-owner", 5_000)

        val resumed = fixture.claim(runId = "resumed", confirmed = true, owner = "restarted-owner")

        val expected = RecoveryResumeSnapshot(RecoveryStage.TEXT, "Uncommitted visible tail", old.id,
            step.step, step.revision, inputMessageExists = true)
        assertEquals(expected, snapshot(resumed))
        assertEquals(resumed, fixture.runs.getValue(fixture.requests.getValue("request").activeRunId!!))
        assertEquals(listOf(input()), fixture.messages.values.toList())
        assertEquals(setOf("stage", "draftText", "sourceRunId", "sourceStep", "inputMessageExists"),
            Json.parseToJsonElement(checkNotNull(resumed.resumeSnapshotJson)).let { (it as kotlinx.serialization.json.JsonObject).keys })
        val frozen = resumed.resumeSnapshotJson
        fixture.drafts[old.id] = fixture.drafts.getValue(old.id).copy(text = "Later change")
        assertEquals(frozen, dao.runRow(resumed.id)?.resumeSnapshotJson)
        assertFalse(dao.saveRecoveryDraft(old.id, "owner", step, "Old-owner callback", 6_000, 0, 32_768))
        assertFalse(dao.commitRecoveryAssistant(old.id, "owner", step, assistant(), 6_000))
    }

    @Test
    fun claimClassifiesNotStartedAndAlreadyPersistedInputWithoutInventingDraft() = runTest {
        val old = ready()
        assertTrue(dao.finishRecoveryRun(old.id, "owner", "INTERRUPTED", null, 3_000))
        val withoutInput = fixture.claim(runId = "without-input", confirmed = true)
        assertEquals(RecoveryResumeSnapshot(RecoveryStage.NOT_STARTED, "", old.id), snapshot(withoutInput))
        assertTrue(dao.commitRecoveryInput(withoutInput.id, "owner", input()))
        assertTrue(dao.finishRecoveryRun(withoutInput.id, "owner", "INTERRUPTED", null, 4_000))

        val withInput = fixture.claim(runId = "with-input", confirmed = true)

        assertEquals(RecoveryStage.TEXT, snapshot(withInput).stage)
        assertTrue(snapshot(withInput).inputMessageExists)
        assertEquals("", snapshot(withInput).draftText)
        assertEquals(withoutInput.id, snapshot(withInput).sourceRunId)
    }

    @Test
    fun claimedSnapshotTracksUnexecutedAndFinishedLedgerAcrossRepeatedInterruptions() = runTest {
        val old = ready()
        val step = checkNotNull(dao.beginRecoveryStep(old.id, "owner", 3_000))
        assertTrue(dao.commitRecoveryAssistant(old.id, "owner", step, assistant(calls = listOf(call)), 4_000))
        assertTrue(dao.finishRecoveryRun(old.id, "owner", "INTERRUPTED", null, 5_000))
        val unexecuted = fixture.claim(runId = "unexecuted", confirmed = true)
        assertEquals(RecoveryStage.TOOLS_NOT_EXECUTED, snapshot(unexecuted).stage)
        assertTrue(dao.commitRecoveryToolResult(unexecuted.id, "owner", toolResult().copy(isError = true), 7_000))
        assertTrue(dao.finishRecoveryRun(unexecuted.id, "owner", "INTERRUPTED", null, 8_000))

        val completed = fixture.claim(runId = "completed", confirmed = true)

        assertEquals(RecoveryStage.TOOLS_COMPLETED, snapshot(completed).stage)
        assertEquals("FINISHED", fixture.tools.getValue(old.id to call.id).status)
        assertEquals(old.id, fixture.tools.getValue(old.id to call.id).runId)
        assertEquals(RecoveryStage.TOOLS_NOT_EXECUTED, snapshot(unexecuted).stage)
    }

    @Test
    fun firstAssistantCommitConsumesInheritedDraftWithoutResurrectingOldRunDrafts() = runTest {
        val old = ready()
        val oldStep = checkNotNull(dao.beginRecoveryStep(old.id, "owner", 3_000))
        assertTrue(dao.saveRecoveryDraft(old.id, "owner", oldStep, "Old visible draft", 4_000, 500, 32_768))
        assertTrue(dao.finishRecoveryRun(old.id, "owner", "INTERRUPTED", null, 5_000))
        val resumed = fixture.claim(runId = "resumed", confirmed = true)
        assertEquals("Old visible draft", snapshot(resumed).draftText)
        val resumedStep = checkNotNull(dao.beginRecoveryStep(resumed.id, "owner", 6_000))
        assertFalse(dao.commitRecoveryAssistant(resumed.id, "wrong-owner", resumedStep, assistant(), 7_000))
        assertEquals("Old visible draft", snapshot(fixture.runs.getValue(resumed.id)).draftText)
        assertTrue(dao.commitRecoveryAssistant(resumed.id, "owner", resumedStep, assistant(), 7_000))
        assertEquals("", snapshot(fixture.runs.getValue(resumed.id)).draftText)
        assertEquals("Old visible draft", fixture.drafts.getValue(old.id).text)
        assertTrue(dao.finishRecoveryRun(resumed.id, "owner", "INTERRUPTED", null, 8_000))

        val third = fixture.claim(runId = "third", confirmed = true)

        assertEquals(RecoveryStage.TEXT, snapshot(third).stage)
        assertEquals("", snapshot(third).draftText)
        assertEquals(resumed.id, snapshot(third).sourceRunId)
    }

    @Test
    fun processDeathAfterFinalAnswerBeforeFinishSettlesOnlyTheProvenTurnOnce() = runTest {
        val run = ready()
        val next = fixture.enqueue("next")
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(), 4_000, finalAnswer = true))
        dao.initializeRecovery("owner", 4_100)
        assertEquals("RUNNING", fixture.requests.getValue("request").status)
        dao.initializeRecovery("second-process", 5_000)
        dao.initializeRecovery("third-process", 6_000)
        assertEquals("COMPLETED", fixture.requests.getValue("request").status)
        assertEquals("COMPLETED", fixture.runs.getValue(run.id).status)
        assertEquals(5_000L, fixture.runs.getValue(run.id).endedAt)
        assertEquals("AWAITING_CONFIRMATION", fixture.requests.getValue(next.id).status)
        assertNull(dao.claimRequest("request", "local", true, "retry", "third-process", 7_000))
        assertEquals(listOf(assistant()), fixture.messages.values.toList())
    }

    @Test
    fun missingFinalMessageOrUnprovenTextDoesNotBecomeSuccessOnRestart() = runTest {
        val run = ready()
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(), 4_000, finalAnswer = true))
        fixture.messages.remove("assistant")
        dao.initializeRecovery("second-process", 5_000)
        assertEquals("INTERRUPTED", fixture.requests.getValue("request").status)
        val retry = fixture.claim(runId = "retry", confirmed = true, owner = "second-process")
        val retryStep = checkNotNull(dao.beginRecoveryStep(retry.id, "second-process", 6_000))
        assertTrue(dao.commitRecoveryAssistant(retry.id, "second-process", retryStep, assistant(), 7_000))
        dao.initializeRecovery("third-process", 8_000)
        assertEquals("INTERRUPTED", fixture.requests.getValue("request").status)
        assertNull(fixture.runs.getValue(retry.id).confirmedFinalMessageId())
    }

    @Test
    fun cleanupFailureAfterProvenAnswerDoesNotReopenTheRequest() = runTest {
        val run = ready()
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(), 4_000, finalAnswer = true))
        assertTrue(dao.finishRecoveryRun(run.id, "owner", "FAILED", null, 5_000))
        assertEquals("COMPLETED", fixture.runs.getValue(run.id).status)
        assertEquals("COMPLETED", fixture.requests.getValue(run.requestId).status)
        assertNull(dao.claimRequest(run.requestId, "local", true, "retry", "next", 6_000))
    }

    @Test
    fun rejectedPlanResultSurvivesDeathBeforeTheRejectionEvent() = runTest {
        val run = ready()
        val queued = fixture.enqueue("next")
        val plan = ToolCall("call", "submitPlan", emptyMap())
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(listOf(plan)), 4_000))
        assertTrue(dao.markRecoveryTool(run.id, "owner", plan.id, true, 5_000))
        assertTrue(dao.commitRecoveryToolResult(run.id, "owner", toolResult().copy(
            toolName = plan.name, content = """{"code":"PLAN_REJECTED"}""", isError = true
        ), 6_000))
        dao.initializeRecovery("new-owner", 7_000)
        dao.initializeRecovery("third-owner", 8_000)
        assertEquals("ABANDONED", fixture.runs.getValue(run.id).status)
        assertEquals("ABANDONED", fixture.requests.getValue(run.requestId).status)
        assertEquals("PLAN_REJECTED", fixture.sessions.getValue("session").autoDispatchBlockedReason)
        assertEquals("AWAITING_CONFIRMATION", fixture.requests.getValue(queued.id).status)
        assertNull(dao.claimRequest(queued.id, "local", true, "retry", "third-owner", 9_000))
        assertTrue(dao.clearRecoveryHold("session"))
        assertNull(dao.claimRequest(run.requestId, "local", true, "original", "third-owner", 10_000))
    }

    @Test
    fun explicitRejectionBeforeToolPersistenceSettlesOnlyItsRunAndOnlyPlanHoldsTheSession() = runTest {
        for (plan in listOf(false, true)) {
            val ledger = RecoveryDaoFixture()
            val repository = RecoveryRepository(ledger.dao)
            val request = repository.enqueue("session", RecoveryRequestPayload("test", "/work"), "local")
            val run = checkNotNull(repository.claim(request.id, "local"))
            val step = checkNotNull(repository.beginStep(run.id))
            val proposed = if (plan) ToolCall("call", "submitPlan", emptyMap()) else call
            assertTrue(repository.commitAssistant(run.id, step, assistant(listOf(proposed))))
            assertTrue(repository.markToolWaitingApproval(run.id, proposed.id))
            if (plan) assertTrue(repository.markToolStarted(run.id, proposed.id))
            repository.recordRejection(run.id, proposed.id, plan)
            assertEquals(proposed.id, snapshot(ledger.runs.getValue(run.id)).rejectedToolCallId)
            RecoveryRepository(ledger.dao).initialize()
            assertEquals("ABANDONED", ledger.requests.getValue(request.id).status)
            assertEquals(if (plan) "PLAN_REJECTED" else null, ledger.sessions.getValue("session").autoDispatchBlockedReason)
            assertNull(repository.claim(request.id, "local", confirmed = true))
        }
    }

    @Test
    fun missingCallAndWrongStepCannotTurnPendingApprovalIntoRejection() = runTest {
        val repository = RecoveryRepository(dao)
        val request = repository.enqueue("session", RecoveryRequestPayload("test", "/work"), "local")
        val run = checkNotNull(repository.claim(request.id, "local"))
        val step = checkNotNull(repository.beginStep(run.id))
        assertTrue(repository.commitAssistant(run.id, step, assistant(listOf(call))))
        assertTrue(repository.markToolWaitingApproval(run.id, call.id))
        repository.recordRejection(run.id, "different-call", plan = false)
        repository.recordRejection(run.id, call.id, plan = true)
        val stored = fixture.runs.getValue(run.id)
        assertNull(stored.resumeSnapshot()?.rejectedToolCallId)
        fixture.runs[run.id] = stored.copy(resumeSnapshotJson = Json.encodeToString(RecoveryResumeSnapshot(
            RecoveryStage.TOOLS_NOT_EXECUTED, "", run.id, step.step, step.revision + 1, rejectedToolCallId = call.id)))
        RecoveryRepository(dao).initialize()
        assertEquals("INTERRUPTED", fixture.requests.getValue(request.id).status)
        assertNull(fixture.sessions.getValue("session").autoDispatchBlockedReason)
    }

    @Test
    fun deferredSecondPlanIsNotARejectionOfTheActivePlan() = runTest {
        val run = ready()
        val plan = ToolCall("first", "submitPlan", emptyMap())
        val deferred = plan.copy(id = "call")
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(listOf(plan, deferred)), 4_000))
        assertTrue(dao.commitRecoveryToolResult(run.id, "owner", toolResult().copy(
            toolName = deferred.name, content = """{"code":"PLAN_BATCH_DEFERRED"}""", isError = true
        ), 6_000))
        dao.initializeRecovery("new-owner", 7_000)
        assertEquals("INTERRUPTED", fixture.requests.getValue(run.requestId).status)
        assertNull(fixture.sessions.getValue("session").autoDispatchBlockedReason)
    }

    @Test
    fun startupInterruptsOldRunAndMarksOnlyStartedToolsUnknownWithoutDispatch() = runTest {
        fixture.enqueue()
        fixture.enqueue("queued")
        val run = fixture.claim()
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        val calls = listOf(call, ToolCall("waiting", "readFile", emptyMap()))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(calls = calls), 4_000))
        assertTrue(dao.markRecoveryTool(run.id, "owner", "call", true, 5_000))
        assertTrue(dao.markRecoveryTool(run.id, "owner", "waiting", false, 5_000))

        dao.initializeRecovery("new-process", 6_000)

        assertEquals("INTERRUPTED", fixture.runs.getValue(run.id).status)
        assertEquals("INTERRUPTED", fixture.requests.getValue("request").status)
        assertEquals("AWAITING_CONFIRMATION", fixture.requests.getValue("queued").status)
        assertEquals("UNKNOWN", fixture.tools.getValue(run.id to "call").status)
        assertEquals("WAITING_APPROVAL", fixture.tools.getValue(run.id to "waiting").status)
        assertNull(dao.claimRequest("request", "local", false, "automatic", "new-process", 7_000))
        assertNull(dao.claimRequest("queued", "local", false, "automatic-queued", "new-process", 7_000))
        assertNull(dao.ownedRunning(run.id, "owner"))
        assertEquals(1, fixture.runs.size)
        assertEquals(1, fixture.messages.size)
    }

    @Test
    fun coldStartProjectsUnexecutedAndUnknownPlaceholdersBeforeAnyResume() = runTest {
        val run = ready()
        val waiting = call.copy(id = "waiting")
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(listOf(call, waiting)), 4_000))
        for (item in listOf(call, waiting)) {
            assertTrue(dao.markRecoveryTool(run.id, "owner", item.id, item == call, 5_000))
            assertTrue(dao.commitRecoveryToolPlaceholder(run.id, "owner", toolResult().copy(
                id = "tool_${item.id}", toolCallId = item.id, content = "[running] pending")))
        }
        dao.initializeRecovery("after-death", 6_000)
        for ((id, code) in listOf(call.id to "RESULT_UNKNOWN", waiting.id to "NOT_EXECUTED")) {
            val result = fixture.messages.getValue("tool_$id")
            assertTrue(result.isError)
            assertTrue(result.content.contains(code))
            assertEquals(toolResult().toolArgs, result.toolArgs)
        }
        assertEquals("UNKNOWN", fixture.tools.getValue(run.id to call.id).status)
        assertEquals("WAITING_APPROVAL", fixture.tools.getValue(run.id to waiting.id).status)
        val previous = fixture.messages.toMap()
        dao.initializeRecovery("after-another-death", 7_000)
        assertEquals(previous, fixture.messages)
    }

    @Test
    fun scopedClaimAndAbandonRejectAStaleQueueHeadWhenAnEarlierRunIsInterruptedAgain() = runTest {
        val workspace = "/work"
        fixture.putSession(ChatSessionEntity("parent", "Parent", 1, 1, workspacePath = workspace))
        fixture.putSession(ChatSessionEntity("session", "Child", 1, 1, workspacePath = workspace, parentId = "parent"))
        val scope = RecoveryScope("parent", workspace, 0)
        val firstRun = ready()
        val second = fixture.enqueue("second")
        assertTrue(dao.awaitRecoveryConfirmation(second.id, 3_000))
        assertEquals(second.id, dao.firstPendingRequestId(second.sessionId, second.generation))
        val secondTarget = PendingRecoveryTarget(second.id, second.sessionId, second.generation, null, emptySet())

        assertTrue(dao.finishRecoveryRun(firstRun.id, "owner", "INTERRUPTED", null, 4_000))
        val writes = fixture.writes.toList()
        assertNull(dao.claimPendingRecovery(scope, secondTarget, "local", false, "out-of-order", "owner", 5_000))
        assertFalse(dao.abandonScopedRecovery(scope, secondTarget, 5_000))
        assertEquals(writes, fixture.writes)
        assertEquals("AWAITING_CONFIRMATION", fixture.requests.getValue(second.id).status)

        val firstTarget = PendingRecoveryTarget(firstRun.requestId, firstRun.sessionId, firstRun.generation, firstRun.id, emptySet())
        assertTrue(dao.abandonScopedRecovery(scope, firstTarget, 6_000))
        val resumed = checkNotNull(dao.claimPendingRecovery(scope, secondTarget, "local", false, "resumed", "owner", 7_000))
        assertEquals(second.id, resumed.requestId)
        assertEquals("ABANDONED", fixture.requests.getValue(firstRun.requestId).status)
        assertEquals("RUNNING", fixture.requests.getValue(second.id).status)
    }

    @Test
    fun scopedClaimRequiresExplicitVerificationOfTheExactUnknownToolCallsBeforeClearingAHold() = runTest {
        val workspace = "/work"
        fixture.putSession(ChatSessionEntity("session", "Session", 1, 1, workspacePath = workspace))
        val old = runningTool()
        assertTrue(dao.holdRecoverySession(old.sessionId, "process_interrupted", 6_000))
        val scope = RecoveryScope(old.sessionId, workspace, old.generation)
        val target = PendingRecoveryTarget(old.requestId, old.sessionId, old.generation, old.id,
            setOf(RecoveryToolCall(call.id, call.name)))
        val differentCall = target.copy(unknownTools = setOf(RecoveryToolCall("stale-call", call.name)))
        val writes = fixture.writes.toList()

        assertNull(dao.claimPendingRecovery(scope, target, "local", false, "unverified", "new-owner", 7_000))
        assertNull(dao.claimPendingRecovery(scope, differentCall, "local", true, "stale", "new-owner", 7_000))
        assertNull(dao.claimPendingRecovery(scope, target.copy(unknownTools = emptySet()), "local", true, "missing", "new-owner", 7_000))
        assertEquals(writes, fixture.writes)
        assertEquals("process_interrupted", fixture.sessions.getValue(old.sessionId).autoDispatchBlockedReason)
        assertEquals("UNKNOWN", fixture.tools.getValue(old.id to call.id).status)
        assertEquals(setOf(old.id), fixture.runs.keys)

        val resumed = checkNotNull(dao.claimPendingRecovery(scope, target, "local", true, "verified", "new-owner", 8_000))
        assertEquals(old.id, snapshot(resumed).sourceRunId)
        assertEquals(RecoveryStage.TOOLS_UNKNOWN, snapshot(resumed).stage)
        assertNull(fixture.sessions.getValue(old.sessionId).autoDispatchBlockedReason)
        assertEquals(resumed.id, fixture.requests.getValue(old.requestId).activeRunId)
    }

    @Test
    fun claimedChildCannotCommitRecoveredToolResultsAfterParentGenerationChanges() = runTest {
        val workspace = "/work"
        val parent = ChatSessionEntity("parent", "Parent", 1, 1, workspacePath = workspace)
        fixture.putSession(parent)
        fixture.putSession(ChatSessionEntity("session", "Child", 1, 1, workspacePath = workspace, parentId = parent.id))
        val old = runningTool()
        assertTrue(dao.finishRecoveryRun(old.id, "owner", "INTERRUPTED", null, 6_000))
        val scope = RecoveryScope(parent.id, workspace, parent.executionGeneration)
        val target = PendingRecoveryTarget(old.requestId, old.sessionId, old.generation, old.id,
            setOf(RecoveryToolCall(call.id, call.name)))
        val claimed = checkNotNull(dao.claimPendingRecovery(scope, target, "local", true, "resumed", "new-owner", 7_000))
        assertEquals(claimed, dao.ownedRunning(claimed.id, "new-owner"))
        fixture.putSession(parent.copy(executionGeneration = 1))
        val writes = fixture.writes.toList()
        val results = listOf(toolResult().copy(isError = true, content = "Verify external effects"))

        assertFalse(dao.commitScopedRecoveryToolResults(scope, target, claimed.id, "new-owner", results, 8_000))
        assertEquals(writes, fixture.writes)
        assertNull(fixture.messages[results.single().id])
        assertEquals("UNKNOWN", fixture.tools.getValue(old.id to call.id).status)
        assertEquals(claimed, dao.ownedRunning(claimed.id, "new-owner"))
    }

    @Test
    fun assistantCommitDeclaresFullCallsStoresMessageAndClearsDraftTogether() = runTest {
        val run = ready()
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.saveRecoveryDraft(run.id, "owner", step, "Visible body", 4_000, 500, 32_768))
        fixture.writes.clear()
        val message = assistant(calls = listOf(call)).copy(reasoning = "private-only", signature = "signature-only",
            thinkingBlocksJson = "[{\"type\":\"thinking\"}]")

        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", step, message, 5_000))

        assertEquals(message, fixture.messages.getValue(message.id))
        val ledger = fixture.tools.getValue(run.id to call.id)
        assertEquals("DECLARED", ledger.status)
        assertEquals(message.id, ledger.assistantMessageId)
        assertFalse(ledger.toString().contains("printf original"))
        assertFalse(ledger.toString().contains("private-only"))
        assertFalse(ledger.toString().contains("signature-only"))
        assertNull(fixture.drafts[run.id])
        assertEquals(step.step, fixture.runs.getValue(run.id).committedStep)
        assertEquals(listOf("declare:call", "message:assistant", "tool:call:DECLARED", "run:run:RUNNING", "clearDraft:run"), fixture.writes)
    }

    @Test
    fun malformedOrConflictingToolDeclarationDoesNotCommitAssistantOrClearDraft() = runTest {
        val run = ready()
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.saveRecoveryDraft(run.id, "owner", step, "Visible", 4_000, 500, 32_768))
        assertFalse(dao.commitRecoveryAssistant(run.id, "owner", step, assistant().copy(toolCallsJson = "[{"), 5_000))
        assertTrue(dao.declareRecoveryTools(run.id, "owner", step, listOf(RecoveryToolCall("different", "readFile")), 5_000))
        assertFalse(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(calls = listOf(call)), 6_000))
        assertTrue(fixture.messages.isEmpty())
        assertEquals("Visible", fixture.drafts.getValue(run.id).text)
    }

    @Test
    fun restartAdvancesRevisionAndRejectsOldDraftAndOldAssistantCompletion() = runTest {
        val run = ready()
        val old = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.saveRecoveryDraft(run.id, "owner", old, "Old stream", 4_000, 500, 32_768))
        assertTrue(dao.declareRecoveryTools(run.id, "owner", old, listOf(RecoveryToolCall("call", "Bash")), 4_000))
        val current = checkNotNull(dao.restartRecoveryStream(run.id, "owner", old, 5_000))
        assertEquals(old.revision + 1, current.revision)
        assertTrue(fixture.tools.isEmpty())
        assertNull(fixture.drafts[run.id])
        assertFalse(dao.saveRecoveryDraft(run.id, "owner", old, "Late old stream", 6_000, 500, 32_768))
        assertFalse(dao.commitRecoveryAssistant(run.id, "owner", old, assistant(), 6_000))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", current, assistant(), 7_000))
        assertNull(dao.restartRecoveryStream(run.id, "owner", current, 8_000))
    }

    @Test
    fun draftWritesAreTimeThrottledAndByteBounded() = runTest {
        val run = ready()
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.saveRecoveryDraft(run.id, "owner", step, "First", 4_000, 500, 6))
        assertFalse(dao.saveRecoveryDraft(run.id, "owner", step, "Next", 4_100, 500, 6))
        assertFalse(dao.saveRecoveryDraft(run.id, "owner", step, "三字节", 4_600, 500, 6))
        assertTrue(dao.saveRecoveryDraft(run.id, "owner", step, "Next", 4_600, 500, 6))
        assertEquals("Next", fixture.drafts.getValue(run.id).text)
    }

    @Test
    fun toolCannotStartBeforeAssistantCommitOrStartTwice() = runTest {
        val run = ready()
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.declareRecoveryTools(run.id, "owner", step, listOf(RecoveryToolCall(call.id, call.name)), 3_000))
        assertFalse(dao.markRecoveryTool(run.id, "owner", call.id, true, 4_000))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(calls = listOf(call)), 5_000))
        assertTrue(dao.markRecoveryTool(run.id, "owner", call.id, false, 6_000))
        assertTrue(dao.markRecoveryTool(run.id, "owner", call.id, true, 7_000))
        assertEquals("STARTED", fixture.tools.getValue(run.id to call.id).status)
        assertFalse(dao.markRecoveryTool(run.id, "owner", call.id, true, 8_000))
        assertFalse(dao.markRecoveryTool(run.id, "owner", call.id, false, 8_000))
        assertNull(dao.beginRecoveryStep(run.id, "owner", 8_000))
        assertFalse(dao.finishRecoveryRun(run.id, "owner", "COMPLETED", null, 8_000))
    }

    @Test
    fun finalToolResultPreservesOriginalMetadataTimingAndMessageOrder() = runTest {
        val run = runningTool()
        val pending = toolResult().copy(content = "[pending]", timestamp = 7, toolActionTitle = "Original title",
            toolStartedAtMs = 100, toolDurationMs = 12)
        fixture.messages[pending.id] = pending
        val result = toolResult().copy(timestamp = 999, toolActionTitle = "New title", toolStartedAtMs = 200, toolDurationMs = 300)

        assertTrue(dao.commitRecoveryToolResult(run.id, "owner", result, 7_000))

        assertEquals(result.copy(timestamp = 7, toolActionTitle = "Original title", toolStartedAtMs = 100, toolDurationMs = 12),
            fixture.messages.getValue(pending.id))
        assertEquals("FINISHED", fixture.tools.getValue(run.id to call.id).status)
        assertEquals(pending.id, fixture.tools.getValue(run.id to call.id).resultMessageId)
        assertFalse(dao.commitRecoveryToolResult(run.id, "owner", result.copy(content = "Late overwrite"), 8_000))
        assertTrue(dao.finishRecoveryRun(run.id, "owner", "COMPLETED", null, 9_000))
        assertFalse(dao.commitRecoveryToolResult(run.id, "owner", result, 10_000))
    }

    @Test
    fun confirmedResumeUsesNewRunAndCanOnlyCloseOldUnknownWithErrorNotExecuteIt() = runTest {
        val old = runningTool()
        dao.initializeRecovery("new-owner", 7_000)
        val resumed = fixture.claim(runId = "resumed", confirmed = true, owner = "new-owner")
        assertNotEquals(old.id, resumed.id)
        assertEquals(RecoveryStage.TOOLS_UNKNOWN, snapshot(resumed).stage)
        assertEquals(old.id, snapshot(resumed).sourceRunId)
        assertEquals("input_request", fixture.requests.getValue("request").inputMessageId)
        assertNull(dao.beginRecoveryStep(resumed.id, "new-owner", 8_000))
        assertFalse(dao.markRecoveryTool(resumed.id, "new-owner", call.id, true, 8_000))
        assertFalse(dao.commitRecoveryToolResult(old.id, "owner", toolResult(), 8_000))
        assertFalse(dao.commitRecoveryToolResult(resumed.id, "new-owner", toolResult(), 8_000))
        assertTrue(dao.commitRecoveryToolResult(resumed.id, "new-owner", toolResult().copy(isError = true, content = "Verify external effects"), 9_000))
        assertEquals("FINISHED", fixture.tools.getValue(old.id to call.id).status)
        assertEquals(RecoveryStep(1, 0), dao.beginRecoveryStep(resumed.id, "new-owner", 10_000))
    }

    @Test
    fun holdCannotBeBypassedByConfirmedClaimAndClearDoesNotResumeAutomatically() = runTest {
        val run = runningTool()
        fixture.enqueue("queued")
        assertTrue(dao.holdRecoverySession("session", "plan_rejected", 7_000))
        assertNull(dao.ownedRunning(run.id, "owner"))
        assertEquals("UNKNOWN", fixture.tools.getValue(run.id to call.id).status)
        assertEquals("AWAITING_CONFIRMATION", fixture.requests.getValue("queued").status)
        assertNull(dao.claimRequest("request", "local", true, "blocked", "owner", 8_000))
        assertNull(dao.claimRequest("queued", "local", true, "blocked-queue", "owner", 8_000))
        assertTrue(dao.clearRecoveryHold("session"))
        assertEquals("INTERRUPTED", fixture.requests.getValue("request").status)
        assertNull(dao.claimRequest("request", "local", false, "still-blocked", "owner", 9_000))
        assertEquals(1, fixture.runs.size)
    }

    @Test
    fun invalidationPreventsLateWritesEvenAfterRestoreRecreatesOriginalGeneration() = runTest {
        val run = runningTool()
        assertTrue(dao.invalidateRecoverySession("session", "restore", true, 7_000))
        assertEquals(1L, fixture.sessions.getValue("session").executionGeneration)
        assertEquals(setOf("session"), fixture.retiredNotificationSessions)
        fixture.sessions["session"] = RecoverySessionGate("session", 0, null)
        fixture.messages.clear()
        fixture.writes.clear()

        assertFalse(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 8_000))
        assertFalse(dao.commitRecoveryInput(run.id, "owner", input()))
        assertFalse(dao.commitRecoveryAssistant(run.id, "owner", RecoveryStep(1, 0), assistant(), 8_000))
        assertNull(dao.freezeRecoveryInputSnapshot(run.id, "owner", "{}"))
        assertNull(dao.claimRequest("request", "local", true, "revived", "owner", 8_000))
        assertTrue(fixture.messages.isEmpty())
        assertTrue(fixture.writes.isEmpty())
    }

    @Test
    fun allExecutionWritesRejectDeletedSessionChangedGenerationAndOwnerFence() = runTest {
        val run = runningTool()
        assertFalse(dao.commitRecoveryToolResult(run.id, "wrong-owner", toolResult(), 7_000))
        fixture.sessions["session"] = RecoverySessionGate("session", 1, null)
        assertFalse(dao.markRecoveryTool(run.id, "owner", call.id, true, 7_000))
        assertFalse(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 7_000))
        fixture.sessions.remove("session")
        fixture.writes.clear()
        assertFalse(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 8_000))
        assertNull(dao.beginRecoveryStep(run.id, "owner", 8_000))
        assertFalse(dao.incrementRecoveryBudget(run.id, "owner", 1, 1, 8_000))
        assertFalse(dao.finishRecoveryRun(run.id, "owner", "COMPLETED", null, 8_000))
        assertTrue(fixture.writes.isEmpty())
    }

    @Test
    fun continuationBudgetSurvivesResumeAndOnlyCountsTokensAndThreeContinuations() = runTest {
        val run = ready()
        assertTrue(dao.incrementRecoveryBudget(run.id, "owner", 32_000, 200_000, 3_000))
        assertTrue(dao.finishRecoveryRun(run.id, "owner", "INTERRUPTED", null, 4_000))
        val next = fixture.claim(runId = "resumed", confirmed = true)
        assertTrue(dao.incrementRecoveryBudget(next.id, "owner", 32_000, 200_000, 5_000))
        assertFalse(dao.incrementRecoveryBudget(next.id, "owner", 1, 1, 6_000))
        assertTrue(dao.incrementRecoveryBudget(next.id, "owner", 0, 0, 7_000))
        assertFalse(dao.incrementRecoveryBudget(next.id, "owner", 0, 0, 8_000))
        val request = fixture.requests.getValue("request")
        assertEquals(3, request.continuationCount)
        assertEquals(64_000L, request.continuationOutputTokens)
        assertEquals(400_000L, request.continuationChars)
    }

    @Test
    fun stableInputAndFrozenSnapshotAreNotRewrittenOnResume() = runTest {
        val run = ready()
        assertTrue(dao.commitRecoveryInput(run.id, "owner", input()))
        assertEquals("{\"version\":1}", dao.freezeRecoveryInputSnapshot(run.id, "owner", "{\"version\":1}"))
        assertTrue(dao.finishRecoveryRun(run.id, "owner", "INTERRUPTED", null, 3_000))
        val next = fixture.claim(runId = "resumed", confirmed = true)
        assertTrue(dao.commitRecoveryInput(next.id, "owner", input().copy(content = "Changed input", timestamp = 999)))
        assertEquals("{\"version\":1}", dao.freezeRecoveryInputSnapshot(next.id, "owner", "{\"version\":2}"))
        assertEquals(input().copy(modelInputSnapshotJson = "{\"version\":1}"), fixture.messages.getValue(input().id))
        assertEquals(1, fixture.messages.size)
    }

    @Test
    fun abandoningStartedRequestFencesCallbacksAndPreservesUnknownAudit() = runTest {
        val run = runningTool()
        assertTrue(dao.abandonRecoveryRequest(run.requestId, 7_000))
        assertEquals("ABANDONED", fixture.requests.getValue(run.requestId).status)
        assertEquals("UNKNOWN", fixture.tools.getValue(run.id to call.id).status)
        assertFalse(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 8_000))
        assertNull(dao.claimRequest(run.requestId, "local", true, "revived", "owner", 8_000))
    }

    @Test
    fun queueEditingAndReorderingAreExactAndCannotMutateRunningOrHeldRequests() = runTest {
        fixture.enqueue()
        fixture.enqueue("second")
        fixture.enqueue("third")
        fixture.claim()
        val editedPayload = Json.encodeToString(com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload("Edited", "~/workspace"))
        assertFalse(dao.updateQueuedRequest("request", editedPayload, 3_000))
        assertTrue(dao.updateQueuedRequest("second", editedPayload, 3_000))
        assertEquals(editedPayload, fixture.requests.getValue("second").payloadJson)
        assertFalse(dao.reorderQueuedRequests("session", listOf("third"), 4_000))
        assertFalse(dao.reorderQueuedRequests("session", listOf("third", "third"), 4_000))
        assertTrue(dao.reorderQueuedRequests("session", listOf("third", "second"), 4_000))
        assertEquals(1L, fixture.requests.getValue("request").queueOrder)
        assertEquals(2L, fixture.requests.getValue("third").queueOrder)
        assertEquals(3L, fixture.requests.getValue("second").queueOrder)
        assertTrue(dao.holdRecoverySession("session", "plan_rejected", 5_000))
        assertFalse(dao.updateQueuedRequest("second", editedPayload, 6_000))
        assertFalse(dao.reorderQueuedRequests("session", listOf("third", "second"), 6_000))
        assertTrue(dao.clearRecoveryHold("session"))
        fixture.enqueue("new-explicit-input")
        assertTrue(dao.claimRequest("new-explicit-input", "local", false, "new-run", "owner", 7_000) != null)
    }

    @Test
    fun resumeInputHasItsOwnFrozenSnapshotAndCannotBeUsedOnFirstRun() = runTest {
        val old = ready()
        assertFalse(dao.commitRecoveryInput(old.id, "owner", input().copy(id = "resume_${old.id}")))
        assertTrue(dao.commitRecoveryInput(old.id, "owner", input()))
        assertEquals("original", dao.freezeRecoveryInputSnapshot(old.id, "owner", "original"))
        assertTrue(dao.finishRecoveryRun(old.id, "owner", "INTERRUPTED", null, 3_000))
        val next = fixture.claim(runId = "resumed", confirmed = true)
        val resumedInput = input().copy(id = "resume_${next.id}", content = "Continue interrupted task", timestamp = 4_000)
        assertTrue(dao.commitRecoveryInput(next.id, "owner", resumedInput))
        assertEquals("resumed", dao.freezeRecoveryInputSnapshot(next.id, "owner", "resumed", resumedInput.id))
        assertNull(dao.freezeRecoveryInputSnapshot(next.id, "owner", "wrong", "resume_${old.id}"))
        assertEquals("original", fixture.messages.getValue(input().id).modelInputSnapshotJson)
        assertEquals("resumed", fixture.messages.getValue(resumedInput.id).modelInputSnapshotJson)
        assertEquals(input().id, fixture.messages.getValue(resumedInput.id).continuationOfMessageId)
    }

    @Test
    fun placeholderAndTimingUseSameFenceAndCannotOverwriteFinalResultOrResurrectDeletedRun() = runTest {
        val run = runningTool()
        val pending = toolResult().copy(content = "[pending]", toolActionTitle = "Original title")
        assertTrue(dao.commitRecoveryToolPlaceholder(run.id, "owner", pending))
        assertEquals("STARTED", fixture.tools.getValue(run.id to call.id).status)
        assertTrue(dao.updateRecoveryToolTiming(run.id, "owner", call.id, 10, null))
        assertTrue(dao.updateRecoveryToolTiming(run.id, "owner", call.id, 99, 12))
        assertTrue(dao.updateRecoveryTurnDuration(run.id, "owner", "assistant", 50))
        assertTrue(dao.updateRecoveryTurnDuration(run.id, "owner", "assistant", 99))
        assertEquals(10L, fixture.messages.getValue(pending.id).toolStartedAtMs)
        assertEquals(12L, fixture.messages.getValue(pending.id).toolDurationMs)
        assertEquals(50L, fixture.messages.getValue("assistant").turnDurationMs)
        assertTrue(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 7_000))
        assertFalse(dao.commitRecoveryToolPlaceholder(run.id, "owner", pending))
        assertEquals("Original result", fixture.messages.getValue(pending.id).content)
        assertTrue(dao.deleteRecoverySession("session", "session_deleted"))
        assertEquals(setOf("session"), fixture.retiredNotificationSessions)
        assertTrue(fixture.requests.isEmpty())
        assertTrue(fixture.runs.isEmpty())
        assertTrue(fixture.tools.isEmpty())
        assertTrue(fixture.drafts.isEmpty())
        assertEquals(1L, fixture.sessions.getValue("session").executionGeneration)
        assertFalse(dao.commitRecoveryToolPlaceholder(run.id, "owner", pending))
        assertFalse(dao.updateRecoveryToolTiming(run.id, "owner", call.id, 100, 100))
        assertFalse(dao.updateRecoveryTurnDuration(run.id, "owner", "assistant", 100))
    }

    @Test
    fun supplementalContinuationIsInsertOnlyAndCannotReplaceSnapshotOrCompactionRows() = runTest {
        val run = ready()
        assertTrue(dao.commitRecoveryInput(run.id, "owner", input()))
        assertEquals("frozen", dao.freezeRecoveryInputSnapshot(run.id, "owner", "frozen"))
        val continuation = input().copy(id = "continuation", content = "Continue output")
        assertTrue(dao.commitRecoverySupplementalInput(run.id, "owner", continuation))
        assertFalse(dao.commitRecoverySupplementalInput(run.id, "owner", continuation.copy(content = "Overwrite")))
        assertFalse(dao.commitRecoverySupplementalInput(run.id, "owner", input().copy(content = "Overwrite original")))
        assertFalse(dao.commitRecoverySupplementalInput(run.id, "owner", continuation.copy(id = "marker", isCompactionMarker = true)))
        assertFalse(dao.commitRecoverySupplementalInput(run.id, "owner", continuation.copy(id = "summary", isContextSummary = true)))
        assertFalse(dao.commitRecoverySupplementalInput(run.id, "owner", continuation.copy(id = "snapshot", modelInputSnapshotJson = "new")))
        assertEquals("frozen", fixture.messages.getValue(input().id).modelInputSnapshotJson)
        assertEquals("input_request", fixture.requests.getValue("request").inputMessageId)
        assertTrue(dao.finishRecoveryRun(run.id, "owner", "INTERRUPTED", null, 3_000))
        assertFalse(dao.commitRecoverySupplementalInput(run.id, "owner", continuation.copy(id = "late")))
    }

    @Test
    fun toolCannotAcknowledgeANotificationBoundAfterSelection() = runTest {
        val run = runningTool()
        val other = fixture.enqueue("other")
        val payload = RecoveryRequestPayload("bound", "~/workspace", notificationSeqs = listOf(9L))
        fixture.requests[other.id] = other.copy(payloadJson = Json.encodeToString(payload))
        assertFalse(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 6_000, listOf(9L)))
        assertEquals("STARTED", fixture.tools.getValue(run.id to call.id).status)
        assertTrue(fixture.deliveredNotificationSeqs.isEmpty())
        assertNull(dao.messageRow("tool_call"))
    }

    @Test
    fun inputAndToolResultAcknowledgeNotificationsOnlyAfterFencedPersistence() = runTest {
        val run = ready()
        fixture.writes.clear()
        assertFalse(dao.commitRecoveryInput(run.id, "wrong-owner", input(), listOf(1)))
        assertTrue(fixture.deliveredNotificationSeqs.isEmpty())
        assertTrue(dao.commitRecoveryInput(run.id, "owner", input(), listOf(1)))
        assertEquals(listOf("message:input_request", "notifications:1"), fixture.writes)
        assertTrue(dao.commitRecoveryInput(run.id, "owner", input(), listOf(2)))
        val marker = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.commitRecoveryAssistant(run.id, "owner", marker, assistant(calls = listOf(call)), 4_000))
        assertTrue(dao.markRecoveryTool(run.id, "owner", call.id, true, 5_000))
        fixture.writes.clear()
        assertTrue(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 6_000, listOf(3)))
        assertEquals(listOf("message:tool_call", "tool:call:FINISHED", "clearDraft:run", "notifications:3"), fixture.writes)
        assertTrue(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 7_000, listOf(4)))
        assertFalse(dao.commitRecoveryToolResult(run.id, "owner", toolResult().copy(content = "conflicting result"), 8_000, listOf(5)))
        assertEquals(setOf(1L, 2L, 3L, 4L), fixture.deliveredNotificationSeqs)
        assertTrue(dao.finishRecoveryRun(run.id, "owner", "INTERRUPTED", null, 9_000))
        assertFalse(dao.commitRecoveryInput(run.id, "owner", input(), listOf(6)))
        assertFalse(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 10_000, listOf(7)))
        assertEquals(setOf(1L, 2L, 3L, 4L), fixture.deliveredNotificationSeqs)
    }

    @Test
    fun streamReservationFencesLateCallbacksPreservesDraftAndChargesOnce() = runTest {
        val run = ready()
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        assertTrue(dao.saveRecoveryDraft(run.id, "owner", step, "visible", 4_000, 0, 32768))
        suspend fun reserve(marker: RecoveryStep = step, text: String = "visible", owner: String = "owner") =
            dao.reserveStreamContinuation(run.id, owner, marker, input().id, text, emptySet(), 1, 2, 5_000)
        assertNull(reserve())
        assertTrue(dao.commitRecoveryInput(run.id, "owner", input().copy(modelInputSnapshotJson = "{}")))
        assertNull(reserve())
        fixture.messages[input().id] = input().copy(modelInputSnapshotJson = """{"content":"Original input"}""")
        assertNull(reserve(text = "changed"))
        assertNull(reserve(owner = "other"))
        val reserved = checkNotNull(reserve())
        assertEquals(step.revision + 1, reserved.revision)
        assertNull(reserve())
        assertNull(reserve(reserved))
        assertFalse(dao.commitRecoveryAssistant(run.id, "owner", step, assistant(), 6_000))
        assertEquals(1, dao.requestRow(run.requestId)?.continuationCount)
        dao.initializeRecovery("new", 7_000)
        assertNull(reserve(reserved))
        val resumed = fixture.claim(runId = "resumed", owner = "new", confirmed = true)
        assertEquals("visible", snapshot(resumed).draftText)
    }

    @Test
    fun streamReservationRequiresFinishedToolEvidenceAndRefusesNewDeclarations() = runTest {
        val run = runningTool()
        assertTrue(dao.commitRecoveryInput(run.id, "owner", input().copy(modelInputSnapshotJson = """{"content":"Original input"}""")))
        assertTrue(dao.commitRecoveryToolResult(run.id, "owner", toolResult(), 6_000))
        val step = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 7_000))
        suspend fun reserve(ids: Set<String> = setOf(call.id), mark: RecoveryStep = step) =
            dao.reserveStreamContinuation(run.id, "owner", mark, input().id, "", ids, 3, 1, 8_000)
        assertNull(reserve(emptySet()))
        val saved = fixture.messages.remove(toolResult().id)!!
        assertNull(reserve())
        fixture.messages[saved.id] = saved
        val reserved = checkNotNull(reserve())
        assertTrue(dao.declareRecoveryTools(run.id, "owner", reserved, listOf(RecoveryToolCall("half", "Bash")), 9_000))
        assertNull(reserve(mark = reserved))
        assertEquals(1, dao.requestRow(run.requestId)?.continuationCount)
    }

    private fun snapshot(run: RecoveryRunEntity): RecoveryResumeSnapshot =
        Json.decodeFromString(checkNotNull(run.resumeSnapshotJson))

    private suspend fun ready(): RecoveryRunEntity {
        fixture.enqueue()
        return fixture.claim()
    }

    private suspend fun runningTool(): RecoveryRunEntity {
        val run = ready()
        val marker = checkNotNull(dao.beginRecoveryStep(run.id, "owner", 3_000))
        check(dao.commitRecoveryAssistant(run.id, "owner", marker, assistant(calls = listOf(call)), 4_000))
        check(dao.markRecoveryTool(run.id, "owner", call.id, true, 5_000))
        return run
    }

    private fun assistant(calls: List<ToolCall> = emptyList()) = AgentMessageEntity(
        "assistant", "session", "ASSISTANT", "Visible response", 10,
        toolCallsJson = calls.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(it) }
    )

    private fun toolResult() = AgentMessageEntity("tool_call", "session", "TOOL", "Original result", 20,
        toolCallId = call.id, toolName = call.name, toolArgs = "{\"command\":\"printf original\"}")

    private fun input() = AgentMessageEntity("input_request", "session", "USER", "Original input", 1)
}
