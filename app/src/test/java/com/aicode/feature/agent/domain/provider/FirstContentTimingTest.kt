package com.aicode.feature.agent.domain.provider

import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

class FirstContentTimingTest {
    @Test
    fun noActualStartLeavesDurationAndFirstContentUnknown() {
        val clock = NanoClock()
        val guard = FirstContentGuard(clock::now)
        clock.advanceMillis(5_000)

        assertNull(guard.requestDurationMillis())
        assertNull(guard.firstContentLatencyMillis())
        guard.receivedContent()
        clock.advanceMillis(500)
        assertNull(guard.requestDurationMillis())
        assertNull(guard.firstContentLatencyMillis())
    }

    @Test
    fun contentBeforeAnActualRequestDoesNotBackfillItsFirstContentTime() = runTest {
        val clock = NanoClock()
        val guard = FirstContentGuard(clock::now)
        guard.receivedContent()
        clock.advanceMillis(5_000)
        val response = ControlledResponseCall()
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { guard.awaitBody(response.call) }
        assertNull(guard.firstContentLatencyMillis())
        clock.advanceMillis(100)
        response.respond()
        assertSame(response.body, awaiting.await())
        assertNull(guard.firstContentLatencyMillis())

        guard.receivedContent()

        assertEquals(100L, guard.firstContentLatencyMillis())
        assertEquals(100L, guard.requestDurationMillis())
    }

    @Test
    fun actualRequestStartExcludesTheFiveSecondWaitBeforeCallEnqueue() = runTest {
        val clock = NanoClock()
        val guard = FirstContentGuard(clock::now)
        clock.advanceMillis(5_000)
        val response = ControlledResponseCall()
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { guard.awaitBody(response.call) }
        assertTrue(response.enqueued)
        assertEquals(0L, guard.requestDurationMillis())
        assertNull(guard.firstContentLatencyMillis())
        clock.advanceMillis(25)
        response.respond()
        assertSame(response.body, awaiting.await())
        assertNull(guard.firstContentLatencyMillis())
        clock.advanceMillis(75)
        guard.receivedContent()
        clock.advanceMillis(400)

        val final = AIStreamChunk.Final(
            AIResponse("done"), guard.requestDurationMillis(), guard.firstContentLatencyMillis()
        )

        assertEquals(500L, final.requestDurationMillis)
        assertEquals(100L, final.firstContentLatencyMillis)
        assertEquals(400L, requireNotNull(final.requestDurationMillis) - requireNotNull(final.firstContentLatencyMillis))
    }

    @Test
    fun laterContentNeverOverwritesTheFirstReceivedContentTimestamp() = runTest {
        val clock = NanoClock()
        val guard = FirstContentGuard(clock::now)
        val response = ControlledResponseCall()
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { guard.awaitBody(response.call) }
        clock.advanceMillis(50)
        response.respond()
        awaiting.await()
        clock.advanceMillis(50)
        guard.receivedContent()
        assertEquals(100L, guard.firstContentLatencyMillis())

        clock.advanceMillis(150)
        guard.receivedContent()
        clock.advanceMillis(250)
        guard.receivedContent()

        assertEquals(100L, guard.firstContentLatencyMillis())
        assertEquals(500L, guard.requestDurationMillis())
    }

    @Test
    fun responseHeadersWithoutContentKeepFirstContentUnknownAtCompletion() = runTest {
        val clock = NanoClock()
        val guard = FirstContentGuard(clock::now)
        val response = ControlledResponseCall()
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { guard.awaitBody(response.call) }
        clock.advanceMillis(200)
        response.respond()
        assertSame(response.body, awaiting.await())
        clock.advanceMillis(300)

        val final = AIStreamChunk.Final(
            AIResponse(""), guard.requestDurationMillis(), guard.firstContentLatencyMillis()
        )

        assertEquals(500L, final.requestDurationMillis)
        assertNull(final.firstContentLatencyMillis)
    }

    @Test
    fun finalDurationAndFirstContentMetadataRemainPairedToTheirOwnAttempt() = runTest {
        val clock = NanoClock()
        val first = FirstContentGuard(clock::now)
        val firstResponse = ControlledResponseCall()
        val firstAwaiting = async(start = CoroutineStart.UNDISPATCHED) { first.awaitBody(firstResponse.call) }
        firstResponse.respond()
        firstAwaiting.await()
        clock.advanceMillis(120)
        first.receivedContent()
        clock.advanceMillis(380)
        val firstFinal = AIStreamChunk.Final(AIResponse("first"), first.requestDurationMillis(), first.firstContentLatencyMillis())

        clock.advanceMillis(5_000)
        val second = FirstContentGuard(clock::now)
        val secondResponse = ControlledResponseCall()
        val secondAwaiting = async(start = CoroutineStart.UNDISPATCHED) { second.awaitBody(secondResponse.call) }
        secondResponse.respond()
        secondAwaiting.await()
        assertNull(second.firstContentLatencyMillis())
        clock.advanceMillis(40)
        second.receivedContent()
        clock.advanceMillis(660)
        val secondFinal = AIStreamChunk.Final(AIResponse("second"), second.requestDurationMillis(), second.firstContentLatencyMillis())

        assertEquals(500L, firstFinal.requestDurationMillis)
        assertEquals(120L, firstFinal.firstContentLatencyMillis)
        assertEquals(700L, secondFinal.requestDurationMillis)
        assertEquals(40L, secondFinal.firstContentLatencyMillis)
        assertEquals(120L, first.firstContentLatencyMillis())
    }

    @Test
    fun failedAttemptWithoutContentDoesNotSupplyTimingToTheNextAttempt() = runTest {
        val clock = NanoClock()
        val failed = FirstContentGuard(clock::now)
        val failedResponse = ControlledResponseCall()
        val failure = ResponseFailure(Any())
        val failedAwaiting = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching { failed.awaitBody(failedResponse.call) }
        }
        clock.advanceMillis(300)
        failedResponse.fail(failure)
        assertSame(failure, failedAwaiting.await().exceptionOrNull())
        assertEquals(300L, failed.requestDurationMillis())
        assertNull(failed.firstContentLatencyMillis())

        clock.advanceMillis(5_000)
        val retry = FirstContentGuard(clock::now)
        val retryResponse = ControlledResponseCall()
        val retryAwaiting = async(start = CoroutineStart.UNDISPATCHED) { retry.awaitBody(retryResponse.call) }
        retryResponse.respond()
        retryAwaiting.await()
        clock.advanceMillis(100)
        retry.receivedContent()
        clock.advanceMillis(400)

        assertEquals(500L, retry.requestDurationMillis())
        assertEquals(100L, retry.firstContentLatencyMillis())
        assertNull(failed.firstContentLatencyMillis())
    }

    @Test
    fun nanosecondTimingsTruncateToWholeMillisecondsOnTheSameClock() = runTest {
        val clock = NanoClock()
        val guard = FirstContentGuard(clock::now)
        val response = ControlledResponseCall()
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { guard.awaitBody(response.call) }
        response.respond()
        awaiting.await()
        clock.advanceNanos(100_999_999)
        guard.receivedContent()
        clock.advanceNanos(399_999_999)

        assertEquals(100L, guard.firstContentLatencyMillis())
        assertEquals(500L, guard.requestDurationMillis())
    }

    private class ResponseFailure(val identity: Any) : IOException("synthetic response failure")

    private class NanoClock {
        private var nanos = 1_000_000_000L
        fun now(): Long = nanos
        fun advanceMillis(millis: Long) { nanos += millis * 1_000_000L }
        fun advanceNanos(delta: Long) { nanos += delta }
    }

    private class ControlledResponseCall {
        val call = mockk<Call<ResponseBody>>()
        val body = "synthetic body".toResponseBody()
        var enqueued = false
            private set
        private lateinit var callback: Callback<ResponseBody>

        init {
            every { call.enqueue(any()) } answers {
                callback = firstArg()
                enqueued = true
                Unit
            }
            every { call.cancel() } returns Unit
        }

        fun respond() { callback.onResponse(call, Response.success(body)) }
        fun fail(failure: Throwable) { callback.onFailure(call, failure) }
    }
}
