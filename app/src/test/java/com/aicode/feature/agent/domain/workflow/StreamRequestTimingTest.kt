package com.aicode.feature.agent.domain.workflow

import android.app.Application
import android.os.SystemClock
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.RetryErrorInfo
import com.aicode.feature.agent.domain.provider.RetryErrorKind
import java.time.Duration
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
class StreamRequestTimingTest {
    private val events = mutableListOf<AgentEvent>()
    private val materializations = mutableListOf<String>()
    private lateinit var stream: StatefulAgentWorkflow.StreamAccumulator

    @Before
    fun setUp() {
        advance(1_000)
        stream = StatefulAgentWorkflow.StreamAccumulator(
            callStartElapsed = SystemClock.elapsedRealtime(),
            materialize = { buffer -> buffer.toString().also { materializations += it } }
        ) { events += it }
    }

    @Test
    fun queuedAndStartedEventsDoNotInventFirstContentOrGenerationSamples() = runTest {
        stream.onChunk(AIStreamChunk.RequestQueued(3))
        assertNull(stream.admittedAtElapsed)
        assertNull(stream.ttfbElapsed)
        advance(5_000)
        stream.onChunk(AIStreamChunk.RequestQueued(1))
        assertNull(stream.admittedAtElapsed)
        assertNull(stream.ttfbElapsed)
        stream.onChunk(AIStreamChunk.RequestStarted)
        assertEquals(SystemClock.elapsedRealtime(), stream.admittedAtElapsed)
        assertNull(stream.ttfbElapsed)
        advance(100)
        stream.emitSpeed()
        stream.finishSpeed(290)
        stream.flush()

        assertEquals(listOf(AgentEvent.RequestQueued(3), AgentEvent.RequestQueued(1), AgentEvent.RequestStarted), events)
        assertNull(stream.finalResponse)
        assertUnknownMetadata(stream)
        assertTrue(stream.text.isEmpty())
        assertTrue(stream.reasoning.isEmpty())
        assertTrue(materializations.isEmpty())
    }

    @Test
    fun queuedRequestWithoutAStartedEventCannotInferFirstContentFromTheQueueClock() = runTest {
        val messageId = stream.messageId
        stream.onChunk(AIStreamChunk.RequestQueued(1))
        advance(5_000)
        stream.onChunk(AIStreamChunk.TextDelta("body"))
        advance(500)
        stream.onChunk(AIStreamChunk.Final(AIResponse("body", outputTokens = 40)))
        stream.finishSpeed(40)
        stream.flush()

        assertNull(stream.admittedAtElapsed)
        assertNull(stream.ttfbElapsed)
        assertUnknownMetadata(stream)
        assertEquals(listOf(AgentEvent.RequestQueued(1), AgentEvent.AssistantDelta("body", messageId)), events)
    }

    @Test
    fun fiveSecondsInQueueStayOutsideTheFiveHundredMillisecondRequest() = runTest {
        stream.onChunk(AIStreamChunk.RequestQueued(2))
        advance(5_000)
        stream.onChunk(AIStreamChunk.RequestStarted)
        val admitted = SystemClock.elapsedRealtime()
        advance(100)
        stream.onChunk(AIStreamChunk.TextDelta("body"))
        advance(400)
        val response = AIResponse("body", outputTokens = 40)
        stream.onChunk(AIStreamChunk.Final(response, requestDurationMillis = 500, firstContentLatencyMillis = 100))
        advance(2_000)
        stream.finishSpeed(response.outputTokens)

        assertEquals(admitted, stream.admittedAtElapsed)
        assertEquals(100L, stream.ttfbElapsed)
        assertEquals(500, stream.completedRequestDurationMillis)
        assertEquals(100, stream.firstContentLatencyMillis)
        assertEquals(400, stream.generationWindowMillis)
        assertSame(response, stream.finalResponse)
        assertEquals(AgentEvent.GenerationSpeed(80.0, estimated = false), events.last())
    }

    @Test
    fun finalMetadataUsesTheProviderPairInsteadOfObservedDeliveryOrCleanupTimes() = runTest {
        stream.onChunk(AIStreamChunk.RequestStarted)
        advance(900)
        stream.onChunk(AIStreamChunk.TextDelta("delayed delivery"))
        assertEquals(900L, stream.ttfbElapsed)
        advance(2_000)

        stream.onChunk(AIStreamChunk.Final(AIResponse("done"), requestDurationMillis = 500, firstContentLatencyMillis = 100))

        assertEquals(500, stream.completedRequestDurationMillis)
        assertEquals(100, stream.firstContentLatencyMillis)
        assertEquals(400, stream.generationWindowMillis)
        assertEquals(900L, stream.ttfbElapsed)
    }

    @Test
    fun finalAverageStillUsesTwoHundredNinetyTokensOverTenSeconds() = runTest {
        stream.onChunk(AIStreamChunk.RequestQueued(1))
        advance(5_000)
        stream.onChunk(AIStreamChunk.RequestStarted)
        advance(6_778)
        stream.onChunk(AIStreamChunk.TextDelta("body"))
        advance(3_222)
        val response = AIResponse("body", outputTokens = 290)
        stream.onChunk(AIStreamChunk.Final(response, requestDurationMillis = 10_000, firstContentLatencyMillis = 6_778))
        advance(5_000)
        stream.flush()
        stream.finishSpeed(response.outputTokens)

        assertEquals(10_000, stream.completedRequestDurationMillis)
        assertEquals(6_778, stream.firstContentLatencyMillis)
        assertEquals(3_222, stream.generationWindowMillis)
        assertEquals(6_778L, stream.ttfbElapsed)
        assertEquals(listOf(AgentEvent.GenerationSpeed(29.0, estimated = false)), events.filterIsInstance<AgentEvent.GenerationSpeed>())
    }

    @Test
    fun missingFinalFieldsNeverFallBackToLocallyObservedFirstContent() = runTest {
        for ((duration, firstContent) in listOf(500L to null, null to 100L, null to null)) {
            val accumulator = accumulator()
            accumulator.onChunk(AIStreamChunk.RequestStarted)
            advance(100)
            accumulator.onChunk(AIStreamChunk.ReasoningDelta("thinking"))
            advance(400)
            accumulator.onChunk(AIStreamChunk.Final(AIResponse("done"), duration, firstContent))

            assertEquals(100L, accumulator.ttfbElapsed)
            assertEquals(duration?.toInt(), accumulator.completedRequestDurationMillis)
            assertNull(accumulator.firstContentLatencyMillis)
            assertNull(accumulator.generationWindowMillis)
        }
    }

    @Test
    fun invalidOrUnrepresentableFinalDurationsKeepPersistedTimingUnknown() = runTest {
        for (duration in listOf(-1L, 0L, Int.MAX_VALUE.toLong() + 1L, Long.MAX_VALUE)) {
            val accumulator = accumulator()
            accumulator.onChunk(AIStreamChunk.Final(AIResponse("done"), duration, firstContentLatencyMillis = 100))

            assertUnknownMetadata(accumulator)
        }
    }

    @Test
    fun negativeOrOutOfRangeFirstContentCannotProduceAGenerationWindow() = runTest {
        for (firstContent in listOf(-1L, 501L, Int.MAX_VALUE.toLong() + 1L, Long.MAX_VALUE)) {
            val accumulator = accumulator()
            accumulator.onChunk(AIStreamChunk.Final(AIResponse("done"), requestDurationMillis = 500, firstContentLatencyMillis = firstContent))

            assertEquals(500, accumulator.completedRequestDurationMillis)
            assertNull(accumulator.firstContentLatencyMillis)
            assertNull(accumulator.generationWindowMillis)
        }
    }

    @Test
    fun zeroGenerationWindowIsUnknownRatherThanAnInfiniteSpeed() = runTest {
        for (duration in listOf(1L, 500L, Int.MAX_VALUE.toLong())) {
            val accumulator = accumulator()
            accumulator.onChunk(AIStreamChunk.Final(AIResponse("done"), duration, firstContentLatencyMillis = duration))

            assertEquals(duration.toInt(), accumulator.completedRequestDurationMillis)
            assertNull(accumulator.firstContentLatencyMillis)
            assertNull(accumulator.generationWindowMillis)
        }
    }

    @Test
    fun zeroFirstContentAndLargestPersistableDurationRetainExactPositiveWindows() = runTest {
        for ((duration, firstContent, window) in listOf(
            Triple(1L, 0L, 1),
            Triple(Int.MAX_VALUE.toLong(), 0L, Int.MAX_VALUE),
            Triple(Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong() - 1L, 1)
        )) {
            val accumulator = accumulator()
            accumulator.onChunk(AIStreamChunk.Final(AIResponse("done"), duration, firstContent))

            assertEquals(duration.toInt(), accumulator.completedRequestDurationMillis)
            assertEquals(firstContent.toInt(), accumulator.firstContentLatencyMillis)
            assertEquals(window, accumulator.generationWindowMillis)
        }
    }

    @Test
    fun retryAndKeySwitchDiscardCompletedMetadataBeforeTheNewAttemptSuppliesItsPair() = runTest {
        val error = RetryErrorInfo(RetryErrorKind.TIMEOUT)
        for ((restart, expected) in listOf(
            AIStreamChunk.Retrying(2, 3, error) to AgentEvent.Retrying(2, 3, error),
            AIStreamChunk.KeySwitched(2, 3) to AgentEvent.KeySwitched(2, 3)
        )) {
            val emitted = mutableListOf<AgentEvent>()
            val accumulator = StatefulAgentWorkflow.StreamAccumulator(SystemClock.elapsedRealtime()) { emitted += it }
            accumulator.onChunk(AIStreamChunk.RequestStarted)
            advance(100)
            accumulator.onChunk(AIStreamChunk.TextDelta("old"))
            accumulator.onChunk(AIStreamChunk.Final(AIResponse("old", outputTokens = 30), 1_000, 100))
            assertEquals(1_000, accumulator.completedRequestDurationMillis)
            assertEquals(100, accumulator.firstContentLatencyMillis)
            assertEquals(900, accumulator.generationWindowMillis)

            accumulator.onChunk(restart)

            assertEquals(expected, emitted.last())
            assertNull(accumulator.finalResponse)
            assertUnknownMetadata(accumulator)
            assertNull(accumulator.ttfbElapsed)
            assertTrue(accumulator.text.isEmpty())
            val afterRestart = emitted.toList()
            accumulator.finishSpeed(30)
            assertEquals(afterRestart, emitted)
            accumulator.onChunk(AIStreamChunk.RequestQueued(1))
            advance(5_000)
            assertUnknownMetadata(accumulator)
            accumulator.onChunk(AIStreamChunk.RequestStarted)
            advance(50)
            accumulator.onChunk(AIStreamChunk.ReasoningDelta("new thinking"))
            assertUnknownMetadata(accumulator)
            advance(450)
            val response = AIResponse("new", outputTokens = 40)
            accumulator.onChunk(AIStreamChunk.Final(response, 500, 50))
            accumulator.finishSpeed(response.outputTokens)

            assertSame(response, accumulator.finalResponse)
            assertEquals(500, accumulator.completedRequestDurationMillis)
            assertEquals(50, accumulator.firstContentLatencyMillis)
            assertEquals(450, accumulator.generationWindowMillis)
            assertEquals(50L, accumulator.ttfbElapsed)
            assertEquals(AgentEvent.GenerationSpeed(80.0, estimated = false), emitted.last())
        }
    }

    @Test
    fun newFinalWithMissingTimingCannotReuseAnEarlierFinalsMetadata() = runTest {
        stream.onChunk(AIStreamChunk.Final(AIResponse("earlier"), 500, 100))
        assertEquals(400, stream.generationWindowMillis)

        val response = AIResponse("latest")
        stream.onChunk(AIStreamChunk.Final(response))

        assertSame(response, stream.finalResponse)
        assertUnknownMetadata(stream)
    }

    private fun accumulator() = StatefulAgentWorkflow.StreamAccumulator(SystemClock.elapsedRealtime()) {}

    private fun assertUnknownMetadata(accumulator: StatefulAgentWorkflow.StreamAccumulator) {
        assertNull(accumulator.completedRequestDurationMillis)
        assertNull(accumulator.firstContentLatencyMillis)
        assertNull(accumulator.generationWindowMillis)
    }

    private fun advance(millis: Long) {
        ShadowSystemClock.advanceBy(Duration.ofMillis(millis))
    }
}
