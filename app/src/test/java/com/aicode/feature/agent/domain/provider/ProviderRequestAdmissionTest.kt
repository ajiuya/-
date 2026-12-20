package com.aicode.feature.agent.domain.provider

import com.aicode.core.net.NetworkStatus
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Timeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class ProviderRequestAdmissionTest(private val protocol: ProviderStreamTimeoutTest.StreamProtocol) {
    private val limiter = ProviderRequestConcurrencyLimiter()
    private var wasOnline = true

    @Before fun setUp() {
        wasOnline = NetworkStatus.isOnline
        NetworkStatus.update(true)
    }

    @After fun tearDown() { NetworkStatus.update(wasOnline) }

    @Test fun queuedStreamHasNoApiOrTimeoutUntilAdmissionAndStartsBeforeNetwork() = runTest {
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("shared", 1) { awaitCancellation() }
        }
        val events = CopyOnWriteArrayList<AIStreamChunk>()
        val harness = Harness {
            assertEquals(listOf(AIStreamChunk.RequestQueued(1), AIStreamChunk.RequestStarted), events.toList())
        }
        harness.provider.firstByteTimeoutMs = 500
        val result = async(start = CoroutineStart.UNDISPATCHED) {
            harness.provider.completeStream("", emptyList()).toList(events)
        }
        assertEquals(listOf(AIStreamChunk.RequestQueued(1)), events.toList())
        advanceTimeBy(60_000)
        runCurrent()
        assertFalse(result.isCompleted)
        assertTrue(harness.calls.isEmpty())
        assertEquals(listOf(AIStreamChunk.RequestQueued(1)), events.toList())
        holder.cancelAndJoin()
        result.await()
        assertEquals(1, harness.calls.size)
        val final = events.filterIsInstance<AIStreamChunk.Final>().single()
        assertEquals("ok", final.response.content)
        assertNotNull(final.requestDurationMillis)
        assertNotNull(final.firstContentLatencyMillis)
        assertTrue(final.firstContentLatencyMillis!! <= final.requestDurationMillis!!)
        assertTrue(final.requestDurationMillis!! < 60_000)
    }

    @Test fun immediateUnlimitedBlankAndMissingLimiterAllStartBeforeApi() = runTest {
        for ((id, limit, configured) in listOf(
            Triple("shared", 1, true), Triple("shared", 0, true),
            Triple("", 1, true), Triple("shared", 1, false)
        )) {
            val events = CopyOnWriteArrayList<AIStreamChunk>()
            val harness = Harness { assertEquals(listOf(AIStreamChunk.RequestStarted), events.toList()) }
            harness.provider.providerId = id
            harness.provider.maxConcurrentRequests = limit
            if (!configured) harness.provider.requestConcurrencyLimiter = null
            harness.provider.completeStream("", emptyList()).toList(events)
            assertEquals(AIStreamChunk.RequestStarted, events.first())
            assertEquals(1, events.count { it == AIStreamChunk.RequestStarted })
            assertTrue(events.none { it is AIStreamChunk.RequestQueued })
            assertEquals("ok", events.filterIsInstance<AIStreamChunk.Final>().single().response.content)
            assertEquals(1, harness.calls.size)
        }
    }

    @Test fun cancelledQueuedStreamNeverCallsApiOrEmitsStartedAndDoesNotLeak() = runTest {
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("shared", 1) { awaitCancellation() }
        }
        val harness = Harness()
        val events = CopyOnWriteArrayList<AIStreamChunk>()
        val queued = launch(start = CoroutineStart.UNDISPATCHED) {
            harness.provider.completeStream("", emptyList()).toList(events)
        }
        assertEquals(listOf(AIStreamChunk.RequestQueued(1)), events.toList())
        queued.cancelAndJoin()
        assertTrue(harness.calls.isEmpty())
        assertEquals(listOf(AIStreamChunk.RequestQueued(1)), events.toList())
        holder.cancelAndJoin()
        val completed = harness.provider.completeStream("", emptyList()).toList()
        assertEquals(AIStreamChunk.RequestStarted, completed.first())
        assertEquals(1, harness.calls.size)
    }

    @Test fun revokedContinuationWhileQueuedCannotReachApiOrConsumeNextPermit() = runTest {
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("shared", 1) { awaitCancellation() }
        }
        val events = CopyOnWriteArrayList<AIStreamChunk>()
        val harness = Harness()
        var current = true
        val fence = StreamOutputFence().apply { verifyAdmission = { current } }
        val queued = async(fence, start = CoroutineStart.UNDISPATCHED) {
            runCatching { harness.provider.completeStream("", emptyList()).toList(events) }.exceptionOrNull()
        }
        assertEquals(listOf(AIStreamChunk.RequestQueued(1)), events.toList())
        current = false
        holder.cancelAndJoin()
        assertTrue(queued.await() is StreamContinuationExpiredException)
        assertTrue(harness.calls.isEmpty())
        assertEquals(listOf(AIStreamChunk.RequestQueued(1)), events.toList())
        assertEquals(AIStreamChunk.RequestStarted, harness.provider.completeStream("", emptyList()).toList().first())
        assertEquals(1, harness.calls.size)
    }

    @Test fun keyFailoverKeepsLogicalPermitWithoutReadmission() = runTest {
        val switching = CompletableDeferred<Unit>()
        val switchAllowed = CompletableDeferred<Unit>()
        val retryEntered = CompletableDeferred<Unit>()
        val firstEvents = CopyOnWriteArrayList<AIStreamChunk>()
        val secondEvents = CopyOnWriteArrayList<AIStreamChunk>()
        val first = Harness()
        first.failureOnFirstCall = true
        first.deferSecondCall = true
        first.onCall = { index -> if (index == 1) retryEntered.complete(Unit) }
        first.provider.keySwitcher = { _, _, _ ->
            switching.complete(Unit)
            switchAllowed.await()
            KeySwitchOutcome("replacement", 2, 2)
        }
        val firstResult = async { first.provider.completeStream("", emptyList()).toList(firstEvents) }
        switching.await()
        val second = Harness()
        val secondResult = async(start = CoroutineStart.UNDISPATCHED) {
            second.provider.completeStream("", emptyList()).toList(secondEvents)
        }
        assertEquals(listOf(AIStreamChunk.RequestQueued(1)), secondEvents.toList())
        assertTrue(second.calls.isEmpty())
        switchAllowed.complete(Unit)
        retryEntered.await()
        assertEquals(2, first.calls.size)
        assertTrue(second.calls.isEmpty())
        assertEquals(1, firstEvents.count { it == AIStreamChunk.RequestStarted })
        assertTrue(firstEvents.none { it is AIStreamChunk.RequestQueued })
        first.calls[1].enqueued.await()
        first.calls[1].respond()
        firstResult.await()
        secondResult.await()
        assertEquals(listOf(AIStreamChunk.KeySwitched(2, 2)), firstEvents.filterIsInstance<AIStreamChunk.KeySwitched>())
        assertEquals(1, firstEvents.count { it == AIStreamChunk.RequestStarted })
        assertEquals(AIStreamChunk.RequestStarted, secondEvents[1])
        assertEquals(1, second.calls.size)
    }

    @Test fun networkRetryKeepsLogicalPermitWithoutReadmission() = runTest {
        val retrying = CompletableDeferred<Unit>()
        val retryEntered = CompletableDeferred<Unit>()
        val firstEvents = CopyOnWriteArrayList<AIStreamChunk>()
        val first = Harness()
        first.failureOnFirstCall = true
        first.firstFailureStatus = 503
        first.deferSecondCall = true
        first.provider.maxNetworkRetries = 1
        first.onCall = { index -> if (index == 1) retryEntered.complete(Unit) }
        val firstResult = async {
            first.provider.completeStream("", emptyList()).collect {
                firstEvents += it
                if (it is AIStreamChunk.Retrying) retrying.complete(Unit)
            }
        }
        retrying.await()
        val secondEvents = CopyOnWriteArrayList<AIStreamChunk>()
        val second = Harness()
        val secondResult = async(start = CoroutineStart.UNDISPATCHED) {
            second.provider.completeStream("", emptyList()).toList(secondEvents)
        }
        assertEquals(listOf(AIStreamChunk.RequestQueued(1)), secondEvents.toList())
        retryEntered.await()
        first.calls[1].enqueued.await()
        assertTrue(second.calls.isEmpty())
        assertEquals(1, firstEvents.count { it == AIStreamChunk.RequestStarted })
        assertTrue(firstEvents.none { it is AIStreamChunk.RequestQueued })
        first.calls[1].respond()
        firstResult.await()
        secondResult.await()
        assertEquals(2, first.calls.size)
        assertEquals(1, firstEvents.filterIsInstance<AIStreamChunk.Retrying>().size)
        assertEquals(1, second.calls.size)
    }

    private inner class Harness(private val beforeCall: () -> Unit = {}) {
        val calls = CopyOnWriteArrayList<ControlledCall>()
        var failureOnFirstCall = false
        var firstFailureStatus = 401
        var deferSecondCall = false
        var onCall: (Int) -> Unit = {}
        val provider: AIProvider = when (protocol) {
            ProviderStreamTimeoutTest.StreamProtocol.OPENAI_CHAT,
            ProviderStreamTimeoutTest.StreamProtocol.OPENAI_RESPONSES -> {
                val api = mockk<OpenAIApi>()
                if (protocol == ProviderStreamTimeoutTest.StreamProtocol.OPENAI_CHAT) {
                    every { api.streamChatCompletion(any(), any(), any(), any()) } answers { call() }
                } else {
                    every { api.streamResponses(any(), any(), any(), any()) } answers { call() }
                }
                OpenAIAdapter(api).apply {
                    useResponseApi = protocol == ProviderStreamTimeoutTest.StreamProtocol.OPENAI_RESPONSES
                }
            }
            ProviderStreamTimeoutTest.StreamProtocol.ANTHROPIC -> {
                val api = mockk<AnthropicApi>()
                every { api.streamMessage(any(), any(), any(), any(), any()) } answers { call() }
                AnthropicAdapter(api)
            }
            ProviderStreamTimeoutTest.StreamProtocol.GEMINI_GENERATE,
            ProviderStreamTimeoutTest.StreamProtocol.GEMINI_INTERACTIONS -> {
                val api = mockk<GeminiApi>()
                if (protocol == ProviderStreamTimeoutTest.StreamProtocol.GEMINI_GENERATE) {
                    every { api.streamGenerateContent(any(), any(), any(), any()) } answers { call() }
                } else {
                    every { api.streamInteraction(any(), any(), any(), any()) } answers { call() }
                }
                GeminiAdapter(api).apply {
                    useResponseApi = protocol == ProviderStreamTimeoutTest.StreamProtocol.GEMINI_INTERACTIONS
                }
            }
        }.apply {
            providerId = "shared"
            requestConcurrencyLimiter = limiter
            maxConcurrentRequests = 1
            firstByteTimeoutMs = 0
            maxNetworkRetries = 0
            apiKey = "synthetic-key"
        }

        private fun call(): ControlledCall {
            beforeCall()
            val index = calls.size
            val body = listOf(protocol.textLine("ok"), protocol.terminalLine())
                .joinToString("\n\n", postfix = "\n\n").toResponseBody("text/event-stream".toMediaType())
            val response = if (index == 0 && failureOnFirstCall) {
                Response.error<ResponseBody>(firstFailureStatus, "{}".toResponseBody("application/json".toMediaType()))
            } else Response.success(body)
            return ControlledCall(response, index == 1 && deferSecondCall).also {
                calls += it
                onCall(index)
            }
        }
    }

    private class ControlledCall(
        private val response: Response<ResponseBody>,
        private val deferred: Boolean
    ) : Call<ResponseBody> {
        private val callback = AtomicReference<Callback<ResponseBody>?>()
        private val cancelled = AtomicBoolean(false)
        private val executed = AtomicBoolean(false)
        val enqueued = CompletableDeferred<Unit>()

        override fun enqueue(callback: Callback<ResponseBody>) {
            check(executed.compareAndSet(false, true))
            this.callback.set(callback)
            enqueued.complete(Unit)
            if (cancelled.get()) cancel() else if (!deferred) respond()
        }

        fun respond() { callback.getAndSet(null)?.onResponse(this, response) }
        override fun cancel() {
            cancelled.set(true)
            callback.getAndSet(null)?.onFailure(this, IOException("cancelled"))
            response.body()?.close()
        }
        override fun isCanceled(): Boolean = cancelled.get()
        override fun isExecuted(): Boolean = executed.get()
        override fun execute(): Response<ResponseBody> = error("Async only")
        override fun clone(): Call<ResponseBody> = error("No clone")
        override fun timeout(): Timeout = Timeout.NONE
        override fun request(): Request = Request.Builder().url("https://example.invalid/").build()
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun protocols(): List<Array<Any>> = ProviderStreamTimeoutTest.StreamProtocol.entries.map { arrayOf<Any>(it) }
    }
}
