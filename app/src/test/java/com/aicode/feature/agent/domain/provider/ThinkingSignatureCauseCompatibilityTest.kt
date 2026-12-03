package com.aicode.feature.agent.domain.provider

import com.aicode.core.network.HttpRequestBodyTransformed
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response

class ThinkingSignatureCauseCompatibilityTest {
    @Test
    fun constructorKeepsArbitraryCauseRawBodyAndSourceMessageIds() {
        val origin = Throwable("Synthetic original cause")
        val sourceIds = listOf("assistant-a", "assistant-b")
        val raw = "Synthetic upstream error body"

        val error = ThinkingSignatureInvalidException(sourceIds, "assistant-b", raw, origin)

        assertSame(origin, error.cause)
        assertEquals(sourceIds, error.sourceMessageIds)
        assertEquals("assistant-b", error.fromMessageId)
        assertEquals(raw, error.upstreamErrorBody)
    }

    @Test
    fun realHttp400KeepsCauseExactLocatorSourcesAndBodyAcrossRepeatedExtractionAndEnrichment() {
        val raw = """{"error":{"message":"messages.4.content.0: Invalid `signature` in `thinking` block"}}"""
        val http = HttpException(Response.error<Any>(400, raw.toResponseBody("application/json".toMediaType())))
        val sources = linkedMapOf(
            1 to ThinkingMessageSource("assistant-a", setOf(0, 1), true),
            4 to ThinkingMessageSource("assistant-b", setOf(0), true),
            6 to ThinkingMessageSource("unsigned", setOf(0), false)
        )
        assertNull(http.response()!!.raw().request.tag(HttpRequestBodyTransformed::class.java))

        val parsed = http.thinkingSignatureError()!!
        val error = parsed.toException(sources, http)!!

        assertSame(http, error.cause)
        assertEquals(400, (error.cause as HttpException).code())
        assertEquals(raw, parsed.rawBody)
        assertEquals("4", parsed.messageIndex)
        assertEquals("0", parsed.contentIndex)
        assertEquals(listOf("assistant-a", "assistant-b"), error.sourceMessageIds)
        assertEquals("assistant-b", error.fromMessageId)
        assertEquals(raw, error.upstreamErrorBody)
        assertSame(error, error.enrichWithHttpErrorBody())
        repeat(2) {
            assertEquals(raw, http.extractRawErrorBody())
            assertEquals(raw, error.extractRawErrorBody())
            assertEquals(parsed, http.thinkingSignatureError())
            val enriched = http.enrichWithHttpErrorBody() as EnrichedHttpException
            assertSame(http, enriched.cause)
            assertEquals(400, enriched.statusCode)
            assertEquals(raw, enriched.upstreamErrorBody)
            assertEquals(raw, enriched.extractRawErrorBody())
            assertEquals(raw, http.extractRawErrorBody())
        }
    }
}
