package com.aicode.feature.agent.domain.provider

import com.aicode.core.net.NetworkStatus
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.anthropic.AnthropicContentBlock
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageResponse
import com.aicode.feature.agent.data.remote.anthropic.AnthropicUsage
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.ChatCompletionResponse
import com.aicode.feature.agent.data.remote.openai.Choice
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.data.remote.openai.OpenAIChatMessage
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
class ProviderCompleteAdmissionTest(private val protocol: ProviderStreamTimeoutTest.StreamProtocol) {
    private val limiter = ProviderRequestConcurrencyLimiter()
    private var wasOnline = true

    @Before fun setUp() {
        wasOnline = NetworkStatus.isOnline
        NetworkStatus.update(true)
    }

    @After fun tearDown() { NetworkStatus.update(wasOnline) }

    @Test fun completeQueuesBeforeApiAndSharesSlotAcrossInstances() = runTest {
        val finishFirst = CompletableDeferred<Unit>()
        val first = Harness().apply { onApi = { finishFirst.await() } }
        val firstResult = async(start = CoroutineStart.UNDISPATCHED) { first.provider.complete("", emptyList()) }
        assertEquals(1, first.calls)
        val second = Harness()
        val secondResult = async(start = CoroutineStart.UNDISPATCHED) { second.provider.complete("", emptyList()) }
        runCurrent()
        assertEquals(0, second.calls)
        assertFalse(secondResult.isCompleted)
        finishFirst.complete(Unit)
        assertEquals("ok", firstResult.await().content)
        assertEquals("ok", secondResult.await().content)
        assertEquals(1, second.calls)
    }

    @Test fun completeKeepsPermitThroughoutNetworkRetry() = runTest {
        val retryEntered = CompletableDeferred<Unit>()
        val finishRetry = CompletableDeferred<Unit>()
        val first = Harness().apply {
            provider.maxNetworkRetries = 1
            onApi = { attempt ->
                if (attempt == 1) throw IOException("Synthetic connection reset")
                retryEntered.complete(Unit)
                finishRetry.await()
            }
        }
        val firstResult = async(start = CoroutineStart.UNDISPATCHED) { first.provider.complete("", emptyList()) }
        assertEquals(1, first.calls)
        val second = Harness()
        val secondResult = async(start = CoroutineStart.UNDISPATCHED) { second.provider.complete("", emptyList()) }
        advanceTimeBy(60_000)
        runCurrent()
        retryEntered.await()
        assertEquals(2, first.calls)
        assertEquals(0, second.calls)
        assertFalse(secondResult.isCompleted)
        finishRetry.complete(Unit)
        assertEquals("ok", firstResult.await().content)
        assertEquals("ok", secondResult.await().content)
        assertEquals(1, second.calls)
    }

    @Test fun cancelledCompleteWhileQueuedNeverCallsApiAndReleasesQueueEntry() = runTest {
        val holder = launch(start = CoroutineStart.UNDISPATCHED) {
            limiter.withPermit("shared", 1) { awaitCancellation() }
        }
        val harness = Harness()
        val queued = launch(start = CoroutineStart.UNDISPATCHED) { harness.provider.complete("", emptyList()) }
        runCurrent()
        assertEquals(0, harness.calls)
        queued.cancelAndJoin()
        holder.cancelAndJoin()
        assertEquals("ok", harness.provider.complete("", emptyList()).content)
        assertEquals(1, harness.calls)
    }

    private inner class Harness {
        var calls = 0
        var onApi: suspend (Int) -> Unit = {}
        private suspend fun entering() { calls++; onApi(calls) }
        val provider: AIProvider = when (protocol) {
            ProviderStreamTimeoutTest.StreamProtocol.OPENAI_CHAT -> {
                val api = mockk<OpenAIApi>()
                coEvery { api.createChatCompletion(any(), any(), any(), any()) } coAnswers {
                    entering()
                    ChatCompletionResponse("id", "chat.completion", 0, "model",
                        listOf(Choice(0, OpenAIChatMessage("assistant", "ok"), null, "stop")), null)
                }
                OpenAIAdapter(api)
            }
            ProviderStreamTimeoutTest.StreamProtocol.OPENAI_RESPONSES -> {
                val api = mockk<OpenAIApi>()
                coEvery { api.createResponses(any(), any(), any(), any()) } coAnswers {
                    entering()
                    JsonParser.parseString("""{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}""").asJsonObject
                }
                OpenAIAdapter(api).apply { useResponseApi = true }
            }
            ProviderStreamTimeoutTest.StreamProtocol.ANTHROPIC -> {
                val api = mockk<AnthropicApi>()
                coEvery { api.createMessage(any(), any(), any(), any(), any()) } coAnswers {
                    entering()
                    AnthropicMessageResponse("id", "message", "assistant", listOf(AnthropicContentBlock("text", text = "ok")),
                        "model", "end_turn", null, usage = AnthropicUsage(1, 1))
                }
                AnthropicAdapter(api)
            }
            ProviderStreamTimeoutTest.StreamProtocol.GEMINI_GENERATE -> {
                val api = mockk<GeminiApi>()
                coEvery { api.generateContent(any(), any(), any(), any()) } coAnswers {
                    entering()
                    JsonParser.parseString("""{"candidates":[{"content":{"parts":[{"text":"ok"}]},"finishReason":"STOP"}]}""").asJsonObject
                }
                GeminiAdapter(api)
            }
            ProviderStreamTimeoutTest.StreamProtocol.GEMINI_INTERACTIONS -> {
                val api = mockk<GeminiApi>()
                coEvery { api.createInteraction(any(), any(), any(), any()) } coAnswers {
                    entering()
                    JsonParser.parseString("""{"status":"completed","steps":[{"type":"model_output","content":[{"type":"text","text":"ok"}]}]}""").asJsonObject
                }
                GeminiAdapter(api).apply { useResponseApi = true }
            }
        }.apply {
            providerId = "shared"
            requestConcurrencyLimiter = limiter
            maxConcurrentRequests = 1
            maxNetworkRetries = 0
            apiKey = "synthetic-key"
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun protocols(): List<Array<Any>> = ProviderStreamTimeoutTest.StreamProtocol.entries.map { arrayOf<Any>(it) }
    }
}
