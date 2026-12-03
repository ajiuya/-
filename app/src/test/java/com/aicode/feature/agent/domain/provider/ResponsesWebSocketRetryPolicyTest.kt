package com.aicode.feature.agent.domain.provider

import com.aicode.core.net.NetworkStatus
import com.aicode.core.util.FileLogger
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ResponsesWebSocketRetryPolicyTest {
    @Before
    fun prepare() {
        mockkObject(NetworkStatus, FileLogger)
        every { NetworkStatus.states } returns MutableStateFlow(NetworkStatus.Snapshot())
        every { NetworkStatus.isOnline } returns true
        every { FileLogger.w(any(), any(), any()) } returns Unit
    }

    @After
    fun cleanup() {
        unmockkObject(NetworkStatus, FileLogger)
    }

    @Test
    fun typedAndWrappedUnknownOutcomesStopBothRetryEntryPointsWhileServiceErrorsStillRetry() = runTest {
        val unknown = ResponsesWebSocketOutcomeUnknownException(StreamApiException("rate_limit_exceeded", "synthetic limit"))
        for (failure in listOf(unknown, IOException("HTTP 429 rate limit; ECONNRESET", unknown))) {
            assertFalse(isRetriableNetworkError(failure))
            assertFalse(isRateLimitError(failure))
            assertFalse(failure.isKeySwitchFailure())

            var requests = 0
            var requestRetries = 0
            val requestFailure = runCatching {
                retryStaircase(maxRetries = 2, onRetry = { _, _, _ -> requestRetries++ }) {
                    requests++
                    throw failure
                }
            }.exceptionOrNull()
            assertSame(failure, requestFailure)
            assertEquals(1, requests)
            assertEquals(0, requestRetries)

            var streams = 0
            var streamRetries = 0
            val streamFailure = runCatching {
                streamWithStaircaseRetry(
                    maxRetries = 2,
                    attemptOnce = { streams++; throw failure },
                    onRetry = { _, _, _ -> streamRetries++ }
                )
            }.exceptionOrNull()
            assertSame(failure, streamFailure)
            assertEquals(1, streams)
            assertEquals(0, streamRetries)
            assertEquals(0L, testScheduler.currentTime)
        }

        val serviceFailure = StreamApiException("upstream_ws_outcome_unknown", "synthetic upstream interruption")
        assertTrue(isRetriableNetworkError(serviceFailure))
        assertFalse(isRateLimitError(serviceFailure))
        assertFalse(serviceFailure.isKeySwitchFailure())
        val attempts = mutableListOf<Long>()
        var retries = 0
        streamWithStaircaseRetry(
            maxRetries = 2,
            attemptOnce = {
                attempts += testScheduler.currentTime
                if (attempts.size == 1) throw serviceFailure
            },
            onRetry = { _, _, _ -> retries++ }
        )
        assertEquals(listOf(0L, 500L), attempts)
        assertEquals(1, retries)
    }
}
