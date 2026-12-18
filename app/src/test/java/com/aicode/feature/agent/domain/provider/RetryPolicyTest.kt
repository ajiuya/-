package com.aicode.feature.agent.domain.provider

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 触发重试的异常 → 用户可见错误摘要（[Throwable.toRetryErrorInfo]）的分类逻辑。
 */
class RetryPolicyTest {

    @Test
    fun retryDiagnosticContainsOnlyClassificationAndHttpStatus() {
        val failure = HttpException(Response.error<Any>(503, "private error content".toResponseBody()))
        assertEquals("kind=SERVER_OVERLOADED status=503", failure.describeForRetryLog())
        assertEquals("private error content", failure.response()?.errorBody()?.string())
        assertEquals("kind=NETWORK", IOException("private.example.test confidential").describeForRetryLog())
    }

    @Test
    fun oversizedRequestDoesNotRetryOrQualifyForKeyRotation() = runTest {
        val failure = StreamApiException("request_too_large", "Request exceeds 16 MiB")
        var attempts = 0
        val regular = runCatching {
            retryStaircase<Unit>(maxRetries = 1) { attempts++; throw failure }
        }
        val streaming = runCatching {
            streamWithStaircaseRetry(maxRetries = 1, attemptOnce = { attempts++; throw failure })
        }
        assertEquals(failure, regular.exceptionOrNull())
        assertEquals(failure, streaming.exceptionOrNull())
        assertEquals(2, attempts)
        assertEquals(false, failure.isKeySwitchFailure())
        assertEquals(false, isRateLimitError(failure))
    }

    @Test
    fun requestDurationIncludesHeadersAndContentButExcludesPreparation() = runTest {
        var nowNanos = 1_000L
        val guard = FirstContentGuard { nowNanos }
        assertNull(guard.requestDurationMillis())
        nowNanos += 80_000_000_000L
        val call = mockk<Call<ResponseBody>>()
        every { call.enqueue(any()) } answers {
            nowNanos += 6_000_000_000L
            firstArg<Callback<ResponseBody>>().onResponse(call, Response.success("body".toResponseBody(null)))
        }
        every { call.cancel() } returns Unit
        every { call.isCanceled } returns false
        guard.awaitBody(call).use {
            assertEquals(6_000L, guard.requestDurationMillis())
            nowNanos += 778_000_000L
            guard.receivedContent()
            nowNanos += 3_222_000_000L
        }
        assertEquals(10_000L, guard.requestDurationMillis())
    }

    @Test
    fun successfulRequestDurationExcludesFailedAttemptAndRetryWaiting() = runTest {
        var nowNanos = 0L
        val failed = FirstContentGuard { nowNanos }
        val failedCall = mockk<Call<ResponseBody>>()
        every { failedCall.enqueue(any()) } answers {
            nowNanos += 50_000_000_000L
            firstArg<Callback<ResponseBody>>().onFailure(failedCall, IOException("disconnected"))
        }
        every { failedCall.cancel() } returns Unit
        every { failedCall.isCanceled } returns false
        try {
            failed.awaitBody(failedCall)
            org.junit.Assert.fail("Expected disconnected request")
        } catch (_: IOException) {
        }
        val successful = FirstContentGuard { nowNanos }
        nowNanos += 30_000_000_000L
        val successfulCall = mockk<Call<ResponseBody>>()
        every { successfulCall.enqueue(any()) } answers {
            nowNanos += 1_000_000_000L
            firstArg<Callback<ResponseBody>>().onResponse(successfulCall, Response.success("body".toResponseBody(null)))
        }
        every { successfulCall.cancel() } returns Unit
        every { successfulCall.isCanceled } returns false
        successful.awaitBody(successfulCall).use {
            successful.receivedContent()
            nowNanos += 1_000_000_000L
        }
        assertEquals(2_000L, successful.requestDurationMillis())
        assertEquals(82_000_000_000L, nowNanos)
    }

    @Test
    fun timeout_covers_waiting_for_headers() = runTest {
        var cancelled = false
        try {
            withFirstContentTimeout(100) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
            org.junit.Assert.fail("Expected timeout")
        } catch (e: SocketTimeoutException) {
            assertEquals(true, cancelled)
        }
    }

    @Test
    fun timeout_closes_body_and_is_retriable() = runTest {
        var closed = false
        try {
            withFirstContentTimeout(100) { guard ->
                guard.attach { closed = true }
                awaitCancellation()
            }
            org.junit.Assert.fail("Expected timeout")
        } catch (e: SocketTimeoutException) {
            assertEquals(true, closed)
            assertEquals(true, isRetriableNetworkError(e))
        }
    }

    @Test
    fun first_content_allows_long_stream_and_preserves_flow_context() = runTest {
        val values = flow {
            withFirstContentTimeout(100) { guard ->
                delay(50)
                guard.receivedContent()
                emit(1)
                delay(1000)
                emit(2)
            }
        }.toList()
        assertEquals(listOf(1, 2), values)
    }

    @Test(timeout = 5000)
    fun timeout_unblocks_blocking_body_read() = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val released = java.util.concurrent.CountDownLatch(1)
        try {
            withFirstContentTimeout(50) { guard ->
                guard.attach { released.countDown() }
                released.await()
            }
            org.junit.Assert.fail("Expected timeout")
        } catch (e: SocketTimeoutException) {
            assertEquals(0L, released.count)
        }
    }

    @Test(timeout = 10000)
    fun real_http1_body_read_is_cancelled_on_timeout() = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val release = java.util.concurrent.CountDownLatch(1)
        val serverThread = Thread {
            try {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
                        flush()
                    }
                    release.await()
                }
            } catch (_: java.io.IOException) {
            }
        }.apply { isDaemon = true; start() }
        val client = okhttp3.OkHttpClient.Builder().readTimeout(0, java.util.concurrent.TimeUnit.SECONDS).build()
        val api = retrofit2.Retrofit.Builder()
            .baseUrl("http://127.0.0.1:${server.localPort}/")
            .client(client)
            .addConverterFactory(retrofit2.converter.gson.GsonConverterFactory.create())
            .build()
            .create(com.aicode.feature.agent.data.remote.openai.OpenAIApi::class.java)
        val call = api.streamChatCompletion(
            "http://127.0.0.1:${server.localPort}/", "test", emptyMap(),
            com.aicode.feature.agent.data.remote.openai.ChatCompletionRequest(model = "test", messages = emptyList(), stream = true)
        )
        try {
            withFirstContentTimeout(500) { guard ->
                val body = guard.awaitBody(call)
                body.use {
                    guard.attach { body.close() }
                    body.charStream().buffered().readLine()
                }
            }
            org.junit.Assert.fail("Expected timeout")
        } catch (e: SocketTimeoutException) {
            assertEquals(true, call.isCanceled)
        } finally {
            release.countDown()
            server.close()
            serverThread.join(1000)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    @Test
    fun zero_timeout_does_not_limit_wait() = runTest {
        withFirstContentTimeout(0) { delay(1000) }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test
    fun user_cancellation_closes_body_without_timeout_conversion() = runTest {
        var closed = false
        var cancellation = false
        val job = launch {
            try {
                withFirstContentTimeout(1000) { guard ->
                    guard.attach { closed = true }
                    awaitCancellation()
                }
            } catch (e: CancellationException) {
                cancellation = true
                throw e
            }
        }
        runCurrent()
        advanceTimeBy(50)
        job.cancel()
        job.join()
        assertEquals(true, closed)
        assertEquals(true, cancellation)
    }

    /**
     * 复刻 provider 的流式结构：重试循环跑在 channelFlow 里，attempt 由首字节超时兜底。
     *
     * buffer(0) 使 send 成为会合点：首个元素被消费端取走后，第二次 send 挂起等待下一个
     * 接收者，100ms 定时器恰在此期间触发——首字节超时的取消信号落在挂起的 send 上，
     * 这正是线上「Flow exception transparency is violated / LLM 调用失败」的触发路径。
     * 因此 provider 侧必须用 channelFlow + send（adapter 有注释说明），若退回 flow + emit，
     * 本测试会以 IllegalStateException（透明性违规）失败。
     */
    @Test
    fun firstContentTimeoutDuringSuspendedNonContentSendRetriesCleanly() = runTest {
        val events = mutableListOf<String>()
        var attempts = 0
        val chunks = channelFlow {
            streamWithStaircaseRetry(
                maxRetries = 1,
                attemptOnce = { onContent ->
                    withFirstContentTimeout(100) { guard ->
                        attempts++
                        if (attempts == 1) {
                            send("request-started")
                            send("waiting-for-first-content")
                            org.junit.Assert.fail("首次尝试应在非正文 send 上被首内容超时打断")
                        } else {
                            guard.receivedContent()
                            onContent()
                            send("recovered")
                        }
                    }
                },
                onRetry = { attempt, max, error ->
                    assertEquals(1, max)
                    assertEquals(RetryErrorInfo(RetryErrorKind.FIRST_CONTENT_TIMEOUT), error)
                    send("retry-$attempt")
                }
            )
        }.buffer(0)

        chunks.collect {
            delay(1_000)
            events.add(it)
        }

        assertEquals(2, attempts)
        assertEquals(listOf("request-started", "retry-1", "recovered"), events)
    }

    @Test
    fun firstContentTimeoutDuringSuspendedSendDoesNotReplayDeliveredOutput() = runTest {
        val events = mutableListOf<String>()
        var attempts = 0
        val chunks = channelFlow {
            streamWithStaircaseRetry(
                maxRetries = 1,
                attemptOnce = { onContent ->
                    withFirstContentTimeout(100) {
                        attempts++
                        onContent()
                        send("content-1")
                        // 会合点挂起（消费端 delay 中），首内容 watchdog 在已有输出后触发。
                        send("content-2")
                        org.junit.Assert.fail("首次尝试应在挂起的 send 上被首内容超时打断")
                    }
                },
                onRetry = { a, _, _ -> send("retry-$a") }
            )
        }.buffer(0)

        val failure = runCatching {
            chunks.collect {
                events.add(it)
                delay(1_000)
            }
        }.exceptionOrNull()

        assertTrue(failure is FirstContentTimeoutException)
        assertEquals(100L, (failure as FirstContentTimeoutException).timeoutMs)
        assertEquals(1, attempts)
        assertEquals(listOf("content-1"), events)
    }

    @Test
    fun partialContentDisconnectDoesNotRetryOrSwitchKey() = runTest {
        var requests = 0
        var keyFailures = 0
        val retries = mutableListOf<Int>()
        try {
            streamWithStaircaseRetry(
                maxRetries = 2,
                onKeyFailure = { _, _ -> keyFailures++; true },
                attemptOnce = { onContent ->
                    requests++
                    onContent()
                    throw IOException("Connection reset")
                },
                onRetry = { attempt, _, _ -> retries.add(attempt) }
            )
            org.junit.Assert.fail("Expected IOException")
        } catch (_: IOException) {
            assertEquals(1, requests)
            assertEquals(0, keyFailures)
            assertEquals(emptyList<Int>(), retries)
        }
    }

    @Test
    fun keySwitchCallbackCannotOverrideNoReplayAfterContent() = runTest {
        val error = StreamApiException("rate_limit_error", "limited")
        var requests = 0
        var retries = 0
        val permissions = mutableListOf<Boolean>()
        val failure = runCatching {
            streamWithStaircaseRetry(
                maxRetries = 2,
                onKeyFailure = { _, canReplay -> permissions += canReplay; true },
                attemptOnce = { onContent ->
                    requests++
                    if (requests == 1) {
                        onContent()
                        throw error
                    }
                },
                onRetry = { _, _, _ -> retries++ }
            )
        }.exceptionOrNull()
        assertEquals(error, failure)
        assertEquals(1, requests)
        assertEquals(0, retries)
        assertEquals(listOf(false), permissions)
    }

    @Test
    fun partialContentDisconnect_withRetriesDisabled_doesNotRetry() = runTest {
        var requests = 0
        try {
            streamWithStaircaseRetry(
                maxRetries = 0,
                attemptOnce = { onContent ->
                    requests++
                    onContent()
                    throw IOException("Connection reset")
                }
            )
            org.junit.Assert.fail("Expected IOException")
        } catch (_: IOException) {
            assertEquals(1, requests)
        }
    }

    private fun httpError(code: Int): HttpException =
        HttpException(Response.error<Any>(code, "{}".toResponseBody(null)))

    @Test
    fun http_429_maps_to_rate_limit() {
        val info = httpError(429).toRetryErrorInfo()
        assertEquals(RetryErrorKind.RATE_LIMIT, info.kind)
        assertEquals(429, info.statusCode)
    }

    @Test
    fun http_5xx_maps_to_server_error() {
        assertEquals(RetryErrorKind.SERVER_ERROR, httpError(500).toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.SERVER_OVERLOADED, httpError(503).toRetryErrorInfo().kind)
        assertEquals(503, httpError(503).toRetryErrorInfo().statusCode)
        assertEquals(RetryErrorKind.SERVER_ERROR, httpError(502).toRetryErrorInfo().kind)
    }

    @Test
    fun timeout_exceptions_map_to_timeout() {
        assertEquals(RetryErrorKind.TIMEOUT, SocketTimeoutException().toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.TIMEOUT, InterruptedIOException().toRetryErrorInfo().kind)
    }

    @Test
    fun network_exceptions_map_to_specific_kinds() {
        assertEquals(RetryErrorKind.DNS_FAILED, UnknownHostException().toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.CONNECTION_REFUSED, ConnectException().toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.SSL_ERROR, SSLException("handshake failed").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.CONNECTION_RESET, IOException("Connection reset by peer").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.CONNECTION_RESET, IOException("unexpected end of stream").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.CONNECTION_RESET, IOException("stream was reset: PROTOCOL_ERROR").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.CONNECTION_RESET, java.net.SocketException("Software caused connection abort").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.NETWORK, IOException("SSE 流被中断").toRetryErrorInfo().kind)
    }

    @Test
    fun stream_api_codes_map_to_specific_kinds() {
        assertEquals(RetryErrorKind.RATE_LIMIT, StreamApiException("rate_limit_exceeded", "m").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.RATE_LIMIT, StreamApiException("insufficient_quota", "m").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.SERVER_OVERLOADED, StreamApiException("server_is_overloaded", "m").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.SERVER_ERROR, StreamApiException("internal_error", "m").toRetryErrorInfo().kind)
        assertEquals(RetryErrorKind.UNKNOWN, StreamApiException("some_other", "m").toRetryErrorInfo().kind)
    }

    @Test
    fun retriable_network_error_classification() {
        // 429 归多 Key 切换，不再走网络重试
        assertEquals(false, isRetriableNetworkError(httpError(429)))
        // 408 与 5xx 仍视为瞬时故障
        assertEquals(true, isRetriableNetworkError(httpError(408)))
        assertEquals(true, isRetriableNetworkError(httpError(500)))
        assertEquals(true, isRetriableNetworkError(httpError(503)))
        // 鉴权/权限/计费类由多 Key 切换处理，不重试
        assertEquals(false, isRetriableNetworkError(httpError(401)))
        assertEquals(false, isRetriableNetworkError(httpError(402)))
        assertEquals(false, isRetriableNetworkError(httpError(403)))
        // 流内限流/额度码同样直接交给多 Key 切换
        assertEquals(false, isRetriableNetworkError(StreamApiException("rate_limit_exceeded", "m")))
        assertEquals(false, isRetriableNetworkError(StreamApiException("insufficient_quota", "m")))
        // 流内服务端故障仍可重试
        assertEquals(true, isRetriableNetworkError(StreamApiException("server_is_overloaded", "m")))
    }

    @Test
    fun status_code_null_for_non_http_errors() {
        assertNull(SocketTimeoutException().toRetryErrorInfo().statusCode)
        assertNull(IOException().toRetryErrorInfo().statusCode)
        assertNull(StreamApiException("server_is_overloaded", "m").toRetryErrorInfo().statusCode)
    }
}
