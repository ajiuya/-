package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.context.CompactionStreamState
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.EnrichedHttpException
import com.aicode.feature.agent.domain.provider.ResponsesWebSocketOutcomeUnknownException
import com.aicode.feature.agent.domain.provider.StreamApiException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CompactionWebSocketRetryTest {
    private fun TestScope.session() = CompactionStreamSession(
        CompactionStreamPolicy(firstChunkTimeoutMs = 200, idleTimeoutMs = 300, totalTimeoutMs = 10_000,
            heartbeatIntervalMs = 50, retryDelayMs = 100)
    ) { testScheduler.currentTime }

    @Test
    fun localFirstAndIdleTimeoutsDoNotReplayWebSocketsAndKeepDefaultSseRetries() = runTest {
        for (hasContent in listOf(false, true)) {
            for (webSocket in listOf(true, false)) {
                val before = testScheduler.currentTime
                val session = session()
                val records = mutableListOf<CompactionStreamAttempt>()
                val updates = mutableListOf<CompactionStreamUpdate>()
                var calls = 0
                var cleanups = 0
                var retries = 0
                val stream = {
                    calls++
                    flow<AIStreamChunk> {
                        try {
                            if (hasContent) {
                                delay(50)
                                emit(AIStreamChunk.TextDelta("partial"))
                            }
                            awaitCancellation()
                        } finally {
                            cleanups++
                        }
                    }
                }
                val failure = runCatching {
                    session.withDeadline {
                        if (webSocket) {
                            session.summarize(stream, { updates.add(it) }, { records.add(it) }, { retries++ },
                                retryLocalTimeouts = false)
                        } else {
                            session.summarize(stream, { updates.add(it) }, { records.add(it) }, { retries++ })
                        }
                    }
                }.exceptionOrNull()
                assertTrue(failure is CompactionStreamException)
                val error = failure as CompactionStreamException
                val code = if (hasContent) "compaction_idle_timeout" else "compaction_first_chunk_timeout"
                assertEquals(code, error.code)
                assertEquals(!webSocket, error.retryable)
                val expectedCalls = if (webSocket) 1 else 2
                assertEquals(expectedCalls, calls)
                assertEquals(expectedCalls, session.attempts)
                assertEquals(expectedCalls, cleanups)
                assertEquals(expectedCalls, records.size)
                assertEquals(expectedCalls - 1, retries)
                assertEquals(expectedCalls - 1, updates.count { it.state == CompactionStreamState.RETRYING })
                assertTrue(records.all { it.errorCode == code && it.response == null && it.outputTokens == 0 })
                val attemptDuration = if (hasContent) 350L else 200L
                assertEquals(attemptDuration * expectedCalls + if (webSocket) 0L else 100L,
                    testScheduler.currentTime - before)
            }
        }
    }

    @Test
    fun typedAndWrappedUnknownOutcomesDiscardPartialWithoutCompactionRetry() = runTest {
        val unknown = ResponsesWebSocketOutcomeUnknownException(StreamApiException("rate_limit_exceeded", "synthetic limit"))
        for (failure in listOf(unknown, IOException("synthetic wrapper", unknown),
            EnrichedHttpException("synthetic wrapper", 429, "synthetic limit", unknown))) {
            val before = testScheduler.currentTime
            val session = session()
            val records = mutableListOf<CompactionStreamAttempt>()
            val updates = mutableListOf<CompactionStreamUpdate>()
            var calls = 0
            var retries = 0
            val caught = runCatching {
                session.withDeadline {
                    session.summarize(
                        stream = {
                            calls++
                            flow {
                                delay(40)
                                emit(AIStreamChunk.TextDelta("partial"))
                                throw failure
                            }
                        },
                        onUpdate = { updates.add(it) },
                        onAttempt = { records.add(it) },
                        onRetry = { retries++ }
                    )
                }
            }.exceptionOrNull()
            assertTrue(caught is CompactionStreamException)
            val classified = caught as CompactionStreamException
            assertEquals("compaction_ws_outcome_unknown", classified.code)
            assertFalse(classified.retryable)
            assertEquals(1, calls)
            assertEquals(1, session.attempts)
            assertEquals(0, retries)
            assertEquals(40L, testScheduler.currentTime - before)
            assertFalse(updates.any { it.state == CompactionStreamState.RETRYING || it.state == CompactionStreamState.NONE })
            assertNull(records.single().response)
            assertEquals(0, records.single().outputTokens)
            assertEquals("compaction_ws_outcome_unknown", records.single().errorCode)
        }
    }

    @Test
    fun disablingLocalTimeoutRetriesPreservesServiceInterruptionAndTerminalTruncationRetries() = runTest {
        for (truncated in listOf(false, true)) {
            val before = testScheduler.currentTime
            val session = session()
            val records = mutableListOf<CompactionStreamAttempt>()
            val updates = mutableListOf<CompactionStreamUpdate>()
            val retryCodes = mutableListOf<String>()
            var calls = 0
            val summary = session.withDeadline {
                session.summarize(
                    stream = {
                        calls++
                        flow {
                            delay(40)
                            if (calls == 1) {
                                emit(AIStreamChunk.TextDelta("partial"))
                                if (!truncated) throw StreamApiException("upstream_ws_outcome_unknown", "synthetic interruption")
                                emit(AIStreamChunk.Final(AIResponse("partial", stopReason = "length", outputTokens = 7)))
                            } else {
                                emit(AIStreamChunk.Final(AIResponse("fresh", stopReason = "stop", outputTokens = 11)))
                            }
                        }
                    },
                    onUpdate = { updates.add(it) },
                    onAttempt = { records.add(it) },
                    onRetry = { retryCodes.add(it.code) },
                    retryLocalTimeouts = false
                )
            }
            val code = if (truncated) "compaction_truncated" else "compaction_upstream_interrupted"
            assertEquals("fresh", summary)
            assertEquals(2, calls)
            assertEquals(2, session.attempts)
            assertEquals(180L, testScheduler.currentTime - before)
            assertEquals(listOf(code), retryCodes)
            assertEquals(listOf(code, null), records.map { it.errorCode })
            assertEquals(listOf(0, 1), records.map { it.retryCount })
            assertEquals(listOf(if (truncated) 7 else 0, 11), records.map { it.outputTokens })
            assertEquals(0L, updates.single { it.state == CompactionStreamState.RETRYING }.receivedCharacters)
            assertEquals(5L, updates.last().receivedCharacters)
            assertEquals(CompactionStreamState.NONE, updates.last().state)
        }
    }

    @Test
    fun rebuildingSessionCannotReplayUnknownOutcomeOrDisabledLocalTimeoutCheckpoint() = runTest {
        for (code in listOf("compaction_ws_outcome_unknown", "compaction_first_chunk_timeout", "compaction_idle_timeout")) {
            val checkpoints = CompactionCheckpoints(now = { testScheduler.currentTime })
            val work = checkpoints.open("session", "same-material")
            val first = session().also { it.restore(work) { checkpoints.updated("session", work) } }
            val allowLocalRetries = code == "compaction_ws_outcome_unknown"
            var calls = 0
            val failure = runCatching {
                first.withDeadline {
                    first.summarize(
                        stream = {
                            calls++
                            flow<AIStreamChunk> {
                                delay(40)
                                if (code == "compaction_ws_outcome_unknown") throw ResponsesWebSocketOutcomeUnknownException()
                                if (code == "compaction_idle_timeout") emit(AIStreamChunk.TextDelta("partial"))
                                awaitCancellation()
                            }
                        },
                        onUpdate = {}, onAttempt = {}, retryLocalTimeouts = allowLocalRetries
                    )
                }
            }.exceptionOrNull()
            assertTrue(failure is CompactionStreamException)
            assertEquals(code, (failure as CompactionStreamException).code)
            assertEquals(1, calls)
            assertEquals(code, work.failure?.code)
            assertEquals(1, work.failure?.retryable)

            val beforeResume = testScheduler.currentTime
            val reopened = checkpoints.open("session", "same-material")
            assertTrue(work === reopened)
            val resumed = session().also { it.restore(reopened) {} }
            var replayCalls = 0
            var replayRecords = 0
            val replayFailure = runCatching {
                resumed.withDeadline {
                    resumed.summarize(
                        stream = {
                            replayCalls++
                            flow { emit(AIStreamChunk.Final(AIResponse("must not be requested", stopReason = "stop"))) }
                        },
                        onUpdate = {}, onAttempt = { replayRecords++ }, retryLocalTimeouts = allowLocalRetries
                    )
                }
            }.exceptionOrNull()
            assertTrue(replayFailure is CompactionStreamException)
            assertEquals(code, (replayFailure as CompactionStreamException).code)
            assertFalse(replayFailure.retryable)
            assertEquals(0, replayCalls)
            assertEquals(0, replayRecords)
            assertEquals(1, resumed.attempts)
            assertEquals(beforeResume, testScheduler.currentTime)
        }
    }

    @Test
    fun rebuildingSessionRetainsRemainingRetryForLegacyServiceInterruptionCheckpoint() = runTest {
        val checkpoints = CompactionCheckpoints(now = { testScheduler.currentTime })
        val work = checkpoints.open("session", "same-material")
        val first = CompactionStreamSession(session().policy.copy(attemptsPerBlock = 1)) { testScheduler.currentTime }
            .also { it.restore(work) { checkpoints.updated("session", work) } }
        val failure = runCatching {
            first.withDeadline {
                first.summarize({ flow { throw StreamApiException("upstream_ws_outcome_unknown", "synthetic interruption") } }, {}, {},
                    retryLocalTimeouts = false)
            }
        }.exceptionOrNull()
        assertTrue(failure is CompactionStreamException)
        assertEquals("compaction_upstream_interrupted", (failure as CompactionStreamException).code)
        assertTrue(failure.retryable)
        assertEquals(1, work.failure?.retryable)

        val resumed = session().also { it.restore(checkpoints.open("session", "same-material")) {} }
        var calls = 0
        val summary = resumed.withDeadline {
            resumed.summarize(
                stream = {
                    calls++
                    flow { emit(AIStreamChunk.Final(AIResponse("fresh", stopReason = "stop"))) }
                },
                onUpdate = {}, onAttempt = {}, retryLocalTimeouts = false
            )
        }
        assertEquals("fresh", summary)
        assertEquals(1, calls)
        assertEquals(2, resumed.attempts)
    }
}
