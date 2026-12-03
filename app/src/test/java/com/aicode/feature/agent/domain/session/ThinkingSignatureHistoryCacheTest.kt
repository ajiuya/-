package com.aicode.feature.agent.domain.session

import androidx.room.InvalidationTracker
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryStep
import com.aicode.feature.agent.domain.tool.ToolCall
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class ThinkingSignatureHistoryCacheTest {
    private val dao = mockk<AgentMessageDao>()
    private val repository = mockk<RecoveryRepository>()
    private val database = mockk<AgentDatabase> {
        every { invalidationTracker } returns mockk<InvalidationTracker>(relaxed = true)
    }
    private val persistence = MessagePersistenceUseCase(dao, database, repository)
    private val step = RecoveryStep(2, 3)
    private val call = ToolCall("completed-call", "readFile", emptyMap())
    private val assistant = AgentMessageEntity("assistant", "session", "ASSISTANT", "Original answer", 1,
        toolCallsJson = Json.encodeToString(listOf(call)), reasoning = "Visible reasoning", signature = "Synthetic signature",
        thinkingBlocksJson = """[{"type":"thinking","thinking":"Visible reasoning","signature":"Synthetic signature"}]""",
        inputTokens = 123)
    private val tool = AgentMessageEntity("tool_${call.id}", "session", "TOOL", "Original completed result", 2,
        toolCallId = call.id, toolName = call.name, toolArgs = "{}", toolActionTitle = "Read original file",
        toolStartedAtMs = 10, toolDurationMs = 17)
    private val stored = AtomicReference(listOf(assistant, tool))

    @Before
    fun setUp() {
        coEvery { dao.getMessagesBySessionOnce("session") } answers { stored.get() }
    }

    @Test
    fun successfulRepairReloadsClearedSnapshotsAndPreservesReasoningCallsAndCompletedResults() = runTest {
        val before = history()
        assertSame(before, history())
        assertEquals("Synthetic signature", before.assistant().signature)
        coEvery { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) } coAnswers {
            clearStoredSnapshots()
            true
        }

        assertTrue(persistence.clearThinkingSnapshots("session", "run", step, listOf(assistant.id)))
        val after = history()

        assertNotSame(before, after)
        assertEquals(before.map { message ->
            if (message is AgentMessage.AssistantMessage) message.copy(signature = "", thinkingBlocksJson = "") else message
        }, after)
        assertEquals(assistant.reasoning, after.assistant().reasoning)
        assertEquals(listOf(call), after.assistant().toolCalls)
        assertEquals(before.filterIsInstance<AgentMessage.ToolResultMessage>(), after.filterIsInstance<AgentMessage.ToolResultMessage>())
        assertSame(after, history())
        coVerify(exactly = 2) { dao.getMessagesBySessionOnce("session") }
        coVerify(exactly = 1) { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) }
    }

    @Test
    fun rejectedRepairLeavesStoredRowsUnchangedAndRebuildsHistoryWithoutRetryingTheWrite() = runTest {
        val before = history()
        val rows = stored.get()
        coEvery { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) } returns false

        assertFalse(persistence.clearThinkingSnapshots("session", "run", step, listOf(assistant.id)))
        val after = history()

        assertEquals(rows, stored.get())
        assertEquals(before, after)
        assertNotSame(before, after)
        assertSame(after, history())
        coVerify(exactly = 2) { dao.getMessagesBySessionOnce("session") }
        coVerify(exactly = 1) { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) }
    }

    @Test
    fun repositoryFailurePropagatesAndInvalidatesThePreviouslyCachedHistory() = runTest {
        val before = history()
        val rows = stored.get()
        val failure = SyntheticTransactionFailure(Any())
        coEvery { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) } throws failure

        try {
            persistence.clearThinkingSnapshots("session", "run", step, listOf(assistant.id))
            fail("The transaction failure must propagate")
        } catch (error: IllegalStateException) {
            assertSame(failure, error)
        }
        val after = history()

        assertEquals(rows, stored.get())
        assertEquals(before, after)
        assertNotSame(before, after)
        assertSame(after, history())
        coVerify(exactly = 2) { dao.getMessagesBySessionOnce("session") }
        coVerify(exactly = 1) { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) }
    }

    @Test
    fun aBuilderStartedBeforeRepairCannotPublishItsOldSnapshotAfterTheRepairReturns() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val captured = stored.get()
        coEvery { dao.getMessagesBySessionOnce("session") } coAnswers {
            entered.complete(Unit)
            release.await()
            captured
        } andThen listOf(assistant.copy(signature = null, thinkingBlocksJson = null), tool)
        coEvery { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) } coAnswers {
            clearStoredSnapshots()
            true
        }
        val build = async { history() }

        try {
            entered.await()
            assertTrue(persistence.clearThinkingSnapshots("session", "run", step, listOf(assistant.id)))
            release.complete(Unit)
            val after = build.await()

            assertEquals("", after.assistant().signature)
            assertEquals("", after.assistant().thinkingBlocksJson)
            assertEquals(assistant.reasoning, after.assistant().reasoning)
            assertSame(after, history())
            coVerify(exactly = 2) { dao.getMessagesBySessionOnce("session") }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun aHistoryCachedDuringTheTransactionIsEvictedWhenTheRepairCommits() = runTest {
        val before = history()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) } coAnswers {
            entered.complete(Unit)
            release.await()
            clearStoredSnapshots()
            true
        }
        val repair = async { persistence.clearThinkingSnapshots("session", "run", step, listOf(assistant.id)) }

        try {
            entered.await()
            val during = history()
            assertEquals(before, during)
            assertNotSame(before, during)
            release.complete(Unit)
            assertTrue(repair.await())
            val after = history()

            assertNotSame(during, after)
            assertEquals("", after.assistant().signature)
            assertEquals("", after.assistant().thinkingBlocksJson)
            assertSame(after, history())
            coVerify(exactly = 3) { dao.getMessagesBySessionOnce("session") }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun aHistoryCachedDuringARejectedTransactionIsRebuiltWithoutChangingItsMessages() = runTest {
        val before = history()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) } coAnswers {
            entered.complete(Unit)
            release.await()
            false
        }
        val repair = async { persistence.clearThinkingSnapshots("session", "run", step, listOf(assistant.id)) }

        try {
            entered.await()
            val during = history()
            assertNotSame(before, during)
            release.complete(Unit)
            assertFalse(repair.await())
            val after = history()

            assertEquals(before, after)
            assertNotSame(during, after)
            assertEquals(listOf(assistant, tool), stored.get())
            assertSame(after, history())
            coVerify(exactly = 3) { dao.getMessagesBySessionOnce("session") }
            coVerify(exactly = 1) { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun aHistoryCachedDuringAFailedTransactionIsEvictedAndTheOriginalFailureIsPreserved() = runTest {
        val before = history()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val failure = SyntheticTransactionFailure(Any())
        coEvery { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) } coAnswers {
            entered.complete(Unit)
            release.await()
            throw failure
        }
        val repair = async {
            try {
                persistence.clearThinkingSnapshots("session", "run", step, listOf(assistant.id))
                fail("The transaction failure must propagate")
            } catch (error: IllegalStateException) {
                assertSame(failure, error)
            }
        }

        try {
            entered.await()
            val during = history()
            assertNotSame(before, during)
            release.complete(Unit)
            repair.await()
            val after = history()

            assertEquals(before, after)
            assertNotSame(during, after)
            assertSame(after, history())
            coVerify(exactly = 3) { dao.getMessagesBySessionOnce("session") }
            coVerify(exactly = 1) { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun cancellationAfterCommitStillEvictsAHistoryCachedBeforeTheCommit() = runTest {
        val before = history()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) } coAnswers {
            entered.complete(Unit)
            withContext(NonCancellable) { release.await() }
            clearStoredSnapshots()
            currentCoroutineContext().cancel(CancellationException("Synthetic cancellation after commit"))
            true
        }
        val repair = async { persistence.clearThinkingSnapshots("session", "run", step, listOf(assistant.id)) }

        try {
            entered.await()
            val during = history()
            assertEquals(before, during)
            assertNotSame(before, during)
            release.complete(Unit)
            try {
                repair.await()
                fail("Cancellation after the commit must reach the caller")
            } catch (expected: CancellationException) {
                assertTrue(repair.isCancelled)
            }
            val after = history()

            assertNotSame(during, after)
            assertEquals("", after.assistant().signature)
            assertEquals("", after.assistant().thinkingBlocksJson)
            assertEquals(assistant.reasoning, after.assistant().reasoning)
            assertEquals(tool, stored.get().last())
            assertSame(after, history())
            coVerify(exactly = 3) { dao.getMessagesBySessionOnce("session") }
            coVerify(exactly = 1) { repository.clearThinkingSnapshots("run", "session", step, listOf(assistant.id)) }
        } finally {
            release.complete(Unit)
        }
    }

    private class SyntheticTransactionFailure(val identity: Any) : IllegalStateException("Synthetic transaction failure")

    private fun clearStoredSnapshots() {
        stored.set(stored.get().map { row ->
            if (row.id == assistant.id) row.copy(signature = null, thinkingBlocksJson = null) else row
        })
    }

    private suspend fun history() = persistence.buildHistory("session", "[pending]")

    private fun List<AgentMessage>.assistant() = filterIsInstance<AgentMessage.AssistantMessage>().single()
}
