package com.aicode.feature.agent.data.local.dao

import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.RecoveryDraftEntity
import com.aicode.feature.agent.data.local.entity.RecoveryToolEntity
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryStep
import com.aicode.feature.agent.domain.recovery.RecoveryToolCall
import com.aicode.feature.agent.domain.tool.ToolCall
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThinkingSignatureRecoveryDaoTest {
    private val fixture = RecoveryDaoFixture()
    private val dao = fixture.dao
    private val target = snapshot("assistant")
    private val second = snapshot("second").copy(
        isError = true, isCompacted = true, isContextSummary = true, isCompactionMarker = true,
        isContextExcluded = true, compactedBySummaryId = "existing-summary"
    )

    @Test
    fun clearsOnlyRequestedAssistantSnapshotsAndPreservesEveryOtherFieldAndLedger() = runTest {
        val step = ready()
        val before = fixture.messages.toMap()
        val ledger = ledger()

        assertTrue(clear(step))

        assertEquals(before.mapValues { (id, message) ->
            if (id in listOf(target.id, second.id)) message.copy(signature = null, thinkingBlocksJson = null) else message
        }, fixture.messages)
        assertEquals(ledger, ledger())
        assertEquals(listOf("session" to listOf(target.id, second.id)), fixture.thinkingSnapshotBatches)
        assertEquals(listOf("clearThinkingSnapshots:session"), fixture.writes)
    }

    @Test
    fun alreadyClearedAssistantRowsStillCountAsOwnedTargets() = runTest {
        val step = ready()
        fixture.messages[target.id] = target.copy(signature = null, thinkingBlocksJson = null)
        val expected = fixture.messages.toMap()

        assertTrue(clear(step, ids = listOf(target.id)))

        assertEquals(expected, fixture.messages)
        assertEquals(listOf("session" to listOf(target.id)), fixture.thinkingSnapshotBatches)
    }

    @Test
    fun rejectsWrongOwnerWithoutWrites() = runTest {
        assertRejected(ready(), owner = "stale-owner")
    }

    @Test
    fun rejectsMissingRunWithoutWrites() = runTest {
        assertRejected(ready(), runId = "missing-run")
    }

    @Test
    fun rejectsReplacedActiveRunWithoutWrites() = runTest {
        val step = ready()
        fixture.requests["request"] = fixture.requests.getValue("request").copy(activeRunId = "new-run")
        assertRejected(step)
    }

    @Test
    fun rejectsChangedSessionGenerationWithoutWrites() = runTest {
        val step = ready()
        fixture.sessions["session"] = fixture.sessions.getValue("session").copy(executionGeneration = 1)
        assertRejected(step)
    }

    @Test
    fun rejectsChangedRequestGenerationWithoutWrites() = runTest {
        val step = ready()
        fixture.requests["request"] = fixture.requests.getValue("request").copy(generation = 1)
        assertRejected(step)
    }

    @Test
    fun rejectsChangedRunGenerationWithoutWrites() = runTest {
        val step = ready()
        fixture.runs["run"] = fixture.runs.getValue("run").copy(generation = 1)
        assertRejected(step)
    }

    @Test
    fun rejectsHeldSessionWithoutWrites() = runTest {
        val step = ready()
        fixture.sessions["session"] = fixture.sessions.getValue("session").copy(autoDispatchBlockedReason = "PLAN_REJECTED")
        assertRejected(step)
    }

    @Test
    fun rejectsMissingSessionWithoutWrites() = runTest {
        val step = ready()
        fixture.sessions.remove("session")
        assertRejected(step)
    }

    @Test
    fun rejectsInterruptedRunWithoutWrites() = runTest {
        val step = ready()
        fixture.runs["run"] = fixture.runs.getValue("run").copy(status = "INTERRUPTED")
        assertRejected(step)
    }

    @Test
    fun rejectsNonRunningRequestWithoutWrites() = runTest {
        val step = ready()
        fixture.requests["request"] = fixture.requests.getValue("request").copy(status = "FAILED")
        assertRejected(step)
    }

    @Test
    fun rejectsMissingRequestWithoutWrites() = runTest {
        val step = ready()
        fixture.requests.remove("request")
        assertRejected(step)
    }

    @Test
    fun rejectsRequestAndRunSessionMismatchWithoutWrites() = runTest {
        val step = ready()
        fixture.requests["request"] = fixture.requests.getValue("request").copy(sessionId = "other")
        assertRejected(step)
    }

    @Test
    fun rejectsDifferentTargetSessionWithoutWrites() = runTest {
        assertRejected(ready(), sessionId = "other")
    }

    @Test
    fun rejectsDifferentStepWithoutWrites() = runTest {
        val step = ready()
        assertRejected(step.copy(step = step.step + 1))
    }

    @Test
    fun rejectsStaleRevisionAfterStreamRestartWithoutWrites() = runTest {
        val old = ready()
        checkNotNull(dao.restartRecoveryStream("run", "owner", old, 4_000))
        assertRejected(old)
    }

    @Test
    fun rejectsAlreadyCommittedStepWithoutWrites() = runTest {
        val step = ready()
        assertTrue(dao.commitRecoveryAssistant("run", "owner", step,
            AgentMessageEntity("committed", "session", "ASSISTANT", "Committed response", 5), 5_000))
        assertRejected(step)
    }

    @Test
    fun rejectsMarkerOlderThanCommittedStepWithoutWrites() = runTest {
        val step = ready()
        fixture.runs["run"] = fixture.runs.getValue("run").copy(committedStep = step.step + 1)
        assertRejected(step)
    }

    @Test
    fun rejectsEmptyTargetListWithoutWrites() = runTest {
        assertRejected(ready(), ids = emptyList())
    }

    @Test
    fun rejectsBlankIdsEvenWhenAnOwnedTargetComesFirst() = runTest {
        val step = ready()
        for (blank in listOf("", " ", "\t\n")) {
            assertRejected(step, ids = listOf(target.id, blank))
        }
    }

    @Test
    fun rejectsDuplicateIdsWithoutWrites() = runTest {
        assertRejected(ready(), ids = listOf(target.id, second.id, target.id))
    }

    @Test
    fun rejectsCrossSessionTargetWithoutClearingEarlierOwnedTargets() = runTest {
        val step = ready()
        val foreign = snapshot("foreign").copy(sessionId = "other")
        fixture.messages[foreign.id] = foreign
        assertRejected(step, ids = listOf(target.id, second.id, foreign.id))
    }

    @Test
    fun rejectsUserTargetWithoutClearingEarlierOwnedTargets() = runTest {
        assertRejected(ready(), ids = listOf(target.id, second.id, "user"))
    }

    @Test
    fun rejectsToolTargetWithoutClearingEarlierOwnedTargetsOrChangingItsResult() = runTest {
        assertRejected(ready(), ids = listOf(target.id, second.id, "tool_result"))
    }

    @Test
    fun rejectsMissingTargetWithoutClearingEarlierOwnedTargets() = runTest {
        assertRejected(ready(), ids = listOf(target.id, second.id, "missing-message"))
    }

    @Test
    fun validatesAllTargetsBeforeWritingAnyOfMoreThanNineHundredIds() = runTest {
        val step = ready()
        val rows = (0 until 901).map { snapshot("bulk-$it") }
        rows.forEach { fixture.messages[it.id] = it }
        assertRejected(step, ids = rows.map { it.id } + "missing-at-end")
    }

    @Test
    fun rejectsCurrentStepToolDeclarationWithoutWrites() = runTest {
        val step = ready()
        assertTrue(dao.declareRecoveryTools("run", "owner", step, listOf(RecoveryToolCall("declared", "readFile")), 4_000))
        assertRejected(step)
    }

    @Test
    fun rejectsCurrentStepToolEvenWhenItsRevisionIsStaleAndStatusIsFinished() = runTest {
        val initial = ready()
        val current = checkNotNull(dao.restartRecoveryStream("run", "owner", initial, 4_000))
        val tool = RecoveryToolEntity("run", "stale", "readFile", current.step, initial.revision,
            "FINISHED", target.id, "tool_result", 4_000)
        fixture.tools[tool.runId to tool.toolCallId] = tool
        assertRejected(current)
    }

    @Test
    fun rejectsNonemptyCurrentDraftWithoutWrites() = runTest {
        val step = ready()
        assertTrue(dao.saveRecoveryDraft("run", "owner", step, "Already visible", 4_000, 0, 32_768))
        assertRejected(step)
    }

    @Test
    fun rejectsWhitespaceCurrentDraftAsVisibleTextWithoutWrites() = runTest {
        val step = ready()
        assertTrue(dao.saveRecoveryDraft("run", "owner", step, " \n", 4_000, 0, 32_768))
        assertRejected(step)
    }

    @Test
    fun permitsAnEmptyCurrentDraftWithoutDeletingOrChangingIt() = runTest {
        val step = ready()
        assertTrue(dao.saveRecoveryDraft("run", "owner", step, "", 4_000, 0, 32_768))
        val before = ledger()

        assertTrue(clear(step))

        assertEquals(before, ledger())
        assertEquals("", fixture.drafts.getValue("run").text)
    }

    @Test
    fun permitsAStaleRevisionDraftAndKeepsItsText() = runTest {
        val old = ready()
        val current = checkNotNull(dao.restartRecoveryStream("run", "owner", old, 4_000))
        val stale = RecoveryDraftEntity("run", old.step, old.revision, "Stale visible text", 3_500)
        fixture.drafts["run"] = stale

        assertTrue(clear(current))

        assertEquals(stale, fixture.drafts["run"])
    }

    @Test
    fun permitsAPreviousStepDraftAndKeepsItsText() = runTest {
        val step = ready()
        val old = RecoveryDraftEntity("run", step.step - 1, step.revision, "Earlier step", 3_500)
        fixture.drafts["run"] = old

        assertTrue(clear(step))

        assertEquals(old, fixture.drafts["run"])
    }

    @Test
    fun completedPreviousStepToolsDoNotBlockRepairAtTheNextUncommittedStep() = runTest {
        val first = ready()
        val call = ToolCall("previous-call", "readFile", emptyMap())
        val assistant = snapshot("previous-assistant").copy(toolCallsJson = Json.encodeToString(listOf(call)))
        assertTrue(dao.commitRecoveryAssistant("run", "owner", first, assistant, 4_000))
        assertTrue(dao.markRecoveryTool("run", "owner", call.id, true, 5_000))
        val result = AgentMessageEntity("tool_${call.id}", "session", "TOOL", "Previous complete result", 6,
            toolCallId = call.id, toolName = call.name, toolArgs = "{}", toolActionTitle = "Read earlier file",
            toolStartedAtMs = 5_000, toolDurationMs = 17)
        assertTrue(dao.commitRecoveryToolResult("run", "owner", result, 6_000))
        val next = checkNotNull(dao.beginRecoveryStep("run", "owner", 7_000))
        val before = ledger()

        assertTrue(clear(next, ids = listOf(assistant.id)))

        assertEquals(first.step + 1, next.step)
        assertEquals(assistant.copy(signature = null, thinkingBlocksJson = null), fixture.messages[assistant.id])
        assertEquals(result, fixture.messages[result.id])
        assertEquals(before, ledger())
        assertEquals("FINISHED", fixture.tools.getValue("run" to call.id).status)
    }

    @Test
    fun splitsMoreThanNineHundredTargetsIntoBoundedBatchesWithoutOmissions() = runTest {
        val step = ready()
        val rows = (0 until 1_803).map { snapshot("bulk-$it") }
        rows.forEach { fixture.messages[it.id] = it }
        val before = fixture.messages.toMap()
        val ids = rows.map { it.id }
        val selected = ids.toSet()
        val ledger = ledger()

        assertTrue(clear(step, ids = ids))

        assertEquals(listOf(900, 900, 3), fixture.thinkingSnapshotBatches.map { it.second.size })
        assertEquals(ids, fixture.thinkingSnapshotBatches.flatMap { it.second })
        assertTrue(fixture.thinkingSnapshotBatches.all { it.first == "session" })
        assertEquals(before.mapValues { (id, message) ->
            if (id in selected) message.copy(signature = null, thinkingBlocksJson = null) else message
        }, fixture.messages)
        assertEquals(ledger, ledger())
    }

    @Test
    fun repositoryUsesItsClaimedOwnerFenceAndAnotherRepositoryCannotClearTheRun() = runTest {
        val repository = RecoveryRepository(dao)
        val request = repository.enqueue("session", RecoveryRequestPayload("Request", "/synthetic/workspace"),
            "local", "repository-request", "repository-input")
        val run = checkNotNull(repository.claim(request.id, "local"))
        val step = checkNotNull(repository.beginStep(run.id))
        fixture.messages[target.id] = target
        val before = ledger()
        val otherOwner = RecoveryRepository(dao)

        assertFalse(otherOwner.clearThinkingSnapshots(run.id, "session", step, listOf(target.id)))
        assertEquals(target, fixture.messages[target.id])
        assertTrue(fixture.thinkingSnapshotBatches.isEmpty())
        assertTrue(repository.clearThinkingSnapshots(run.id, "session", step, listOf(target.id)))

        assertEquals(target.copy(signature = null, thinkingBlocksJson = null), fixture.messages[target.id])
        assertEquals(before, ledger())
    }

    private suspend fun ready(): RecoveryStep {
        fixture.enqueue()
        fixture.claim()
        val step = checkNotNull(dao.beginRecoveryStep("run", "owner", 3_000))
        val rows = listOf(target, second, snapshot("untargeted"), snapshot("user").copy(role = "USER"),
            snapshot("tool_result").copy(role = "TOOL", toolCallsJson = null, toolCallId = "result",
                toolName = "readFile", toolArgs = "{}", content = "Original tool result", isError = true,
                toolActionTitle = "Read original file", toolStartedAtMs = 10, toolDurationMs = 20))
        rows.forEach { fixture.messages[it.id] = it }
        fixture.writes.clear()
        return step
    }

    private suspend fun clear(
        step: RecoveryStep,
        runId: String = "run",
        owner: String = "owner",
        sessionId: String = "session",
        ids: List<String> = listOf(target.id, second.id)
    ) = dao.clearRecoveryThinkingSnapshots(runId, owner, sessionId, step, ids)

    private suspend fun assertRejected(
        step: RecoveryStep,
        runId: String = "run",
        owner: String = "owner",
        sessionId: String = "session",
        ids: List<String> = listOf(target.id, second.id)
    ) {
        val messages = fixture.messages.toMap()
        val ledger = ledger()
        val writes = fixture.writes.toList()
        val batches = fixture.thinkingSnapshotBatches.toList()

        assertFalse(clear(step, runId, owner, sessionId, ids))

        assertEquals(messages, fixture.messages)
        assertEquals(ledger, ledger())
        assertEquals(writes, fixture.writes)
        assertEquals(batches, fixture.thinkingSnapshotBatches)
    }

    private fun ledger(): List<Any> = listOf(
        fixture.sessions.toMap(), fixture.requests.toMap(), fixture.runs.toMap(), fixture.tools.toMap(),
        fixture.drafts.toMap(), fixture.todos.toMap(), fixture.deliveredNotificationSeqs.toSet(),
        fixture.retiredNotificationSessions.toSet(), fixture.initializations
    )

    private fun snapshot(id: String) = AgentMessageEntity(
        id = id, sessionId = "session", role = "ASSISTANT", content = "Public content $id", timestamp = 1,
        toolCallsJson = Json.encodeToString(listOf(ToolCall("history-$id", "readFile", emptyMap()))),
        reasoning = "Visible reasoning $id", signature = "Synthetic signature $id",
        thinkingBlocksJson = """[{"type":"thinking","thinking":"Visible reasoning $id","signature":"Synthetic signature $id"},{"type":"redacted_thinking","data":"synthetic"}]""",
        attachmentsJson = "[]", inputTokens = 123, outputTokens = 45, cachedInputTokens = 67,
        contextInputTokens = 234, contextInputBudget = 4_096, contextEstimated = false,
        contextBreakdownJson = "{}", turnDurationMs = 90, modelInputSnapshotJson = "{}",
        continuationOfMessageId = "earlier-$id", continuationDraft = "Earlier visible text"
    )
}
