package com.aicode.feature.agent.data.remote.openai

import android.content.Context
import com.aicode.R
import com.aicode.di.AgentModule
import com.aicode.feature.agent.domain.provider.StreamApiException
import com.aicode.feature.agent.domain.provider.streamWithStaircaseRetry
import com.aicode.feature.agent.domain.provider.withFirstContentTimeout
import com.google.gson.Gson
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import okhttp3.Call
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.await
import retrofit2.converter.gson.GsonConverterFactory

class ChatCompletionRequestConverterFactoryTest {
    private fun retrofit(limit: Long? = null): Retrofit {
        val gson = Gson()
        val builder = Retrofit.Builder().baseUrl("https://fixture.invalid/")
        if (limit != null) {
            builder.addConverterFactory(ChatCompletionRequestConverterFactory(gson, limit) { "Limit: $it" })
        }
        return builder.addConverterFactory(GsonConverterFactory.create(gson)).build()
    }

    private inline fun <reified T : Any> Retrofit.encode(value: T): RequestBody =
        requireNotNull(requestBodyConverter<T>(T::class.java, emptyArray(), emptyArray()).convert(value))

    private fun RequestBody.bytes(): ByteArray = Buffer().also { writeTo(it) }.readByteArray()

    @Test
    fun exactUtf8LimitMatchesGsonIncludingEscapesAndSplitSurrogates() {
        fun chat(content: String) = ChatCompletionRequest(
            model = "test", messages = listOf(OpenAIChatMessage("user", content)),
            stream = true, stream_options = StreamOptions(), max_tokens = 200
        )
        val pair = "\uD83D\uDE00"
        val prefix = Gson().toJson(chat(pair)).indexOf(pair)
        val request = chat("x".repeat(4095 - prefix) + pair + "中文<&>\n\t\"".repeat(1024))
        val expected = retrofit().encode(request).bytes()
        assertEquals(4095, expected.decodeToString().indexOf(pair))
        val actual = retrofit(expected.size.toLong()).encode(request)
        assertArrayEquals(expected, actual.bytes())
        assertEquals(expected.size.toLong(), actual.contentLength())
        assertEquals("application/json; charset=UTF-8", actual.contentType().toString())
        assertFalse(actual.isOneShot())
        assertArrayEquals(expected, actual.bytes())
        val error = assertThrows(StreamApiException::class.java) {
            retrofit(expected.size - 1L).encode(request)
        }
        assertEquals("request_too_large", error.code)
    }

    @Test
    fun rejectedChunksNeverEnterTheBuffer() {
        val buffer = Buffer()
        val stream = ByteLimitedOutputStream(buffer, 8) { "Limit: $it" }
        stream.write(1)
        assertThrows(StreamApiException::class.java) { stream.write(ByteArray(8)) }
        assertEquals(1L, buffer.size)
        stream.write(ByteArray(9), 1, 7)
        assertThrows(StreamApiException::class.java) { stream.write(2) }
        assertEquals(8L, buffer.size)
    }

    @Test
    fun otherBodyTypesUseDefaultGson() {
        val body: Any = mapOf("input" to "large".repeat(100))
        val image = ImageGenerationRequest(model = "test", prompt = "image")
        val default = retrofit()
        val limited = retrofit(1)
        assertArrayEquals(default.encode(body).bytes(), limited.encode(body).bytes())
        assertArrayEquals(default.encode(image).bytes(), limited.encode(image).bytes())
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun localSizeFailureDuringFirstContentTimeoutDoesNotRepeatEncoding() = runTest {
        var encodes = 0
        val converter = ChatCompletionRequestConverterFactory(Gson(), 1) {
            encodes++
            testScheduler.advanceTimeBy(101)
            "Request too large"
        }
        val api = Retrofit.Builder().baseUrl("https://fixture.invalid/")
            .callFactory { error("Unexpected network call") }
            .addConverterFactory(converter)
            .addConverterFactory(GsonConverterFactory.create())
            .build().create(OpenAIApi::class.java)
        val request = ChatCompletionRequest("test", emptyList(), stream = true)
        val failure = runCatching {
            streamWithStaircaseRetry(maxRetries = 1, attemptOnce = {
                val call = api.streamChatCompletion("chat/completions", "", request = request)
                withFirstContentTimeout(100, prepareCall = call) { guard ->
                    guard.awaitBody(call).close()
                }
            })
        }.exceptionOrNull()
        assertEquals(1, encodes)
        assertEquals("request_too_large", (failure as StreamApiException).code)
    }

    @Test
    fun streamPreparationCreatesOneCallAndOnlyAwaitSendsIt() = runTest {
        var created = 0
        var sent = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            sent++
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body("data: [DONE]\n\n".toResponseBody()).build()
        }.build()
        try {
            val api = retrofit(1024).newBuilder().callFactory { request ->
                created++
                client.newCall(request)
            }.build().create(OpenAIApi::class.java)
            val request = ChatCompletionRequest("test", emptyList(), stream = true)
            val call = api.streamChatCompletion("chat/completions", "", request = request)
            withFirstContentTimeout(0, prepareCall = call) { guard ->
                assertEquals(1, created)
                assertEquals(0, sent)
                assertFalse(call.isExecuted)
                guard.awaitBody(call).use { assertEquals("data: [DONE]\n\n", it.string()) }
            }
            assertEquals(1, created)
            assertEquals(1, sent)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun oversizedChatRequestsFailBeforeCreatingNetworkCalls() = runTest {
        var created = 0
        val calls = object : Call.Factory {
            override fun newCall(request: Request): Call {
                created++
                error("Unexpected network call")
            }
        }
        val context = mockk<Context>()
        every { context.getString(R.string.agent_request_too_large, 16L) } returns "Request exceeds 16 MiB"
        val api = AgentModule.provideOpenAIApi(AgentModule.provideOpenAIRetrofit(calls, context))
        val request = ChatCompletionRequest(
            model = "test",
            messages = listOf(OpenAIChatMessage("user", "汉".repeat(16 * 1024 * 1024 / 3)))
        )
        val regular = runCatching {
            api.createChatCompletion("chat/completions", "", request = request)
        }
        val streaming = runCatching {
            api.streamChatCompletion("chat/completions", "", request = request.copy(stream = true)).await().close()
        }
        assertEquals(0, created)
        assertEquals("request_too_large", (regular.exceptionOrNull() as StreamApiException).code)
        assertEquals("request_too_large", (streaming.exceptionOrNull() as StreamApiException).code)
    }
}
