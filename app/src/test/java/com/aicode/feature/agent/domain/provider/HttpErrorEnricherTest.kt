package com.aicode.feature.agent.domain.provider

import kotlinx.coroutines.CancellationException
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HttpErrorEnricherTest {
    @Test
    fun repeatedExtractionAndEnrichmentKeepTheOriginalBodyAndHttpCause() {
        val raw = "\n  {\"error\":{\"message\":\"request detail\"}}  \n"
        val body = CountingBody(raw)
        val error = httpError(body)

        assertEquals(raw, error.extractRawErrorBody())
        assertEquals(raw, error.extractRawErrorBody())
        repeat(2) {
            val enriched = error.enrichWithHttpErrorBody() as EnrichedHttpException
            assertEquals("HTTP 400: request detail", enriched.message)
            assertEquals(400, enriched.statusCode)
            assertEquals(raw, enriched.upstreamErrorBody)
            assertEquals(raw, enriched.extractRawErrorBody())
            assertSame(error, enriched.cause)
            assertSame(enriched, enriched.enrichWithHttpErrorBody())
        }
        assertEquals(1, body.sourceReads)
    }

    @Test
    fun emptyAndWhitespaceBodiesAreNegativelyCached() {
        for (raw in listOf("", "  \n\t")) {
            val body = CountingBody(raw)
            val error = httpError(body)

            repeat(3) { assertNull(error.extractRawErrorBody()) }
            assertNull((error.enrichWithHttpErrorBody() as EnrichedHttpException).upstreamErrorBody)
            assertEquals(1, body.sourceReads)
        }
    }

    @Test
    fun failedBodyReadIsNegativelyCached() {
        val body = CountingBody("", IOException("body unavailable"))
        val error = httpError(body)

        repeat(3) { assertNull(error.extractRawErrorBody()) }
        assertNull((error.enrichWithHttpErrorBody() as EnrichedHttpException).upstreamErrorBody)
        assertEquals(1, body.sourceReads)
    }

    @Test
    fun concurrentReadersShareOneBodyRead() {
        val body = CountingBody("{\"error\":{\"message\":\"detail\"}}")
        val error = httpError(body)
        val executor = Executors.newFixedThreadPool(4)
        try {
            val reads = (1..8).map { executor.submit(Callable { error.extractRawErrorBody() }) }
            reads.forEach { assertEquals("{\"error\":{\"message\":\"detail\"}}", it.get(5, TimeUnit.SECONDS)) }
            assertEquals(1, body.sourceReads)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun bodyReadCancellationIsPropagated() {
        val cancellation = CancellationException("cancelled")
        val body = CountingBody("", cancellation)
        val error = httpError(body)

        try {
            error.extractRawErrorBody()
            throw AssertionError("Expected cancellation")
        } catch (caught: CancellationException) {
            assertSame(cancellation, caught)
        }
        assertEquals(1, body.sourceReads)
    }

    @Test
    fun nonHttpErrorsRemainUnchanged() {
        val error = IOException("network unavailable")
        assertNull(error.extractRawErrorBody())
        assertSame(error, error.enrichWithHttpErrorBody())
    }

    private fun httpError(body: ResponseBody) = HttpException(Response.error<Any>(400, body))

    private class CountingBody(raw: String, private val readError: Exception? = null) : ResponseBody() {
        private val buffer = Buffer().writeUtf8(raw)
        var sourceReads = 0
            private set

        override fun contentType(): MediaType = "application/json".toMediaType()
        override fun contentLength(): Long = -1L
        override fun source(): BufferedSource {
            sourceReads++
            readError?.let { throw it }
            return buffer
        }
    }
}
