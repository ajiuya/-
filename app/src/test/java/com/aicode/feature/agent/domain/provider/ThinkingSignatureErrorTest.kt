package com.aicode.feature.agent.domain.provider

import com.aicode.core.network.HttpRequestBodyTransformed
import com.aicode.core.util.UpstreamErrorBodyCarrier
import com.google.gson.Gson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

class ThinkingSignatureErrorTest {
    private val cause = IllegalStateException("HTTP 400")
    private val sources = linkedMapOf(
        1 to ThinkingMessageSource("assistant-a", setOf(0, 1), true),
        4 to ThinkingMessageSource("assistant-b", setOf(0), true),
        6 to ThinkingMessageSource("unsigned", setOf(0), false)
    )

    @Test
    fun bothExplicitSignatureMessagesAreRecognizedOnlyInHttp400ErrorMessage() {
        for (detail in listOf("Invalid `signature` in `thinking` block", "Invalid signature in thinking block")) {
            val body = body(detail)
            assertTrue(parseThinkingSignatureError(400, body) != null)
            for (status in listOf(200, 401, 403, 422, 429, 500)) {
                assertNull(parseThinkingSignatureError(status, body))
            }
            assertNull(parseThinkingSignatureError(400, Gson().toJson(mapOf("message" to detail))))
            assertNull(parseThinkingSignatureError(400, Gson().toJson(mapOf("error" to mapOf("message" to "bad request"), "detail" to detail))))
        }
    }

    @Test
    fun ordinary400MalformedBodiesAndUnrelatedSignaturesAreNotRecognized() {
        for (raw in listOf(
            "", "not json", "[]", "null", "{", """{"error":{"message":42}}""",
            body("Invalid API key signature"), body("Missing signature in thinking block"),
            body("Invalid thinking block"), body("Expected thinking or redacted_thinking"),
            body("Invalid signature in thinking blockade")
        )) {
            assertNull(parseThinkingSignatureError(400, raw))
        }
    }

    @Test
    fun validPositionCarriesAllSentSignedSourcesAndAnExactStart() {
        val raw = body("messages.4.content.0: Invalid `signature` in `thinking` block")
        val error = parseThinkingSignatureError(400, raw)!!.toException(sources, cause)!!

        assertEquals(listOf("assistant-a", "assistant-b"), error.sourceMessageIds)
        assertEquals("assistant-b", error.fromMessageId)
        assertEquals(raw, (error as UpstreamErrorBodyCarrier).upstreamErrorBody)
        assertSame(cause, error.cause)
        assertFalse((error as Throwable) is IOException)
        assertFalse(isRetriableNetworkError(error))
        assertSame(error, error.enrichWithHttpErrorBody())
    }

    @Test
    fun transformedHttpRequestStillMatchesSignatureErrorButNeverCreatesRecoveryException() {
        for (prefix in listOf("messages.4.content.0: ", "", "messages.[REDACTED].content.[REDACTED]: ")) {
            val raw = body(prefix + "Invalid signature in thinking block")
            val request = Request.Builder()
                .url("https://example.com/v1/messages")
                .tag(HttpRequestBodyTransformed::class.java, HttpRequestBodyTransformed)
                .build()
            val rawResponse = okhttp3.Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(400)
                .message("Bad Request")
                .build()
            val httpError = HttpException(Response.error<Any>(raw.toResponseBody("application/json".toMediaType()), rawResponse))

            assertSame(HttpRequestBodyTransformed, httpError.response()!!.raw().request.tag(HttpRequestBodyTransformed::class.java))
            val parsed = httpError.thinkingSignatureError()!!
            assertEquals(raw, parsed.rawBody)
            assertNull(parsed.toException(sources, httpError))
            val enriched = httpError.enrichWithHttpErrorBody() as EnrichedHttpException
            assertEquals(raw, enriched.upstreamErrorBody)
            assertSame(httpError, enriched.cause)
        }
    }

    @Test
    fun quotedOrParenthesizedLocationsStillResolveTheExactStart() {
        for (position in listOf("`messages.1.content.0`", "(messages.1.content.0)", "messages.1.content.0.")) {
            val parsed = parseThinkingSignatureError(400, body("Invalid signature in thinking block at $position"))!!
            val error = parsed.toException(sources, cause)!!

            assertEquals(listOf("assistant-a", "assistant-b"), error.sourceMessageIds)
            assertEquals("assistant-a", error.fromMessageId)
        }
    }

    @Test
    fun absentOrMaskedPositionFallsBackOnlyToSentSignedAssistants() {
        for (prefix in listOf("", "messages.[REDACTED].content.[REDACTED]: ", "messages.***.content.***: ")) {
            val error = parseThinkingSignatureError(400, body(prefix + "Invalid signature in thinking block"))!!
                .toException(sources, cause)!!

            assertEquals(listOf("assistant-a", "assistant-b"), error.sourceMessageIds)
            assertNull(error.fromMessageId)
        }
    }

    @Test
    fun invalidMessageOrContentIndicesNeverExpandToAllSignedAssistants() {
        for (position in listOf(
            "messages.0.content.0", "messages.2.content.0", "messages.-1.content.0",
            "messages.100.content.0", "messages.1.content.-1", "messages.1.content.2",
            "messages.4.content.99", "messages.999999999999999999999.content.0",
            "messages.1.content.999999999999999999999", "messages.invalid.content.0",
            "messages.0.content.[REDACTED]", "messages.[REDACTED].content.99",
            "messages.1.content", "messages.6.content.0", "messages.+1.content.0",
            "messages.1.content.+0", "messages.1.content.-0"
        )) {
            val parsed = parseThinkingSignatureError(400, body("$position: Invalid signature in thinking block"))!!
            assertNull("Unexpected recovery for $position", parsed.toException(sources, cause))
        }
    }

    @Test
    fun maskedMessageIndexCannotUseUnsignedThinkingToAuthorizeSignedSources() {
        val mixedSources = linkedMapOf(
            1 to ThinkingMessageSource("signed-a", setOf(0), true),
            3 to ThinkingMessageSource("unsigned-b", setOf(2), false)
        )
        val invalid = parseThinkingSignatureError(400, body("messages.[REDACTED].content.2: Invalid signature in thinking block"))!!
        val valid = parseThinkingSignatureError(400, body("messages.[REDACTED].content.0: Invalid signature in thinking block"))!!

        assertNull(invalid.toException(mixedSources, cause))
        val error = valid.toException(mixedSources, cause)!!
        assertEquals(listOf("signed-a"), error.sourceMessageIds)
        assertNull(error.fromMessageId)
    }

    @Test
    fun noSignedAssistantInRequestDoesNotCreateRecoveryException() {
        val parsed = parseThinkingSignatureError(400, body("Invalid signature in thinking block"))!!

        assertNull(parsed.toException(emptyMap(), cause))
        assertNull(parsed.toException(mapOf(0 to sources.getValue(6)), cause))
    }

    @Test
    fun fallbackIdsAreDistinctAndKeepRequestOrder() {
        val duplicateSources = linkedMapOf(
            1 to sources.getValue(1),
            3 to sources.getValue(1),
            5 to sources.getValue(4)
        )
        val parsed = parseThinkingSignatureError(400, body("Invalid signature in thinking block"))!!

        assertEquals(listOf("assistant-a", "assistant-b"), parsed.toException(duplicateSources, cause)!!.sourceMessageIds)
    }

    private fun body(message: String) = Gson().toJson(mapOf("error" to mapOf("message" to message)))
}
