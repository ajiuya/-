package com.aicode.feature.settings.data.remote

import android.content.Context
import com.aicode.R
import com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aicode.feature.settings.domain.model.ProviderType
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ModelApiServiceCancellationTest {
    private fun context(): Context = mockk<Context>().also { context ->
        every { context.getString(R.string.provider_fetch_success, any<Int>(), any<Long>()) } returns "models fetched"
        every { context.getString(R.string.provider_test_success, any<Long>()) } returns "connected"
        every { context.getString(R.string.settings_models_fetch_failed) } returns "fetch failed"
    }

    private suspend fun request(service: ModelApiService, url: String, fetch: Boolean): ModelTestResult =
        if (fetch) {
            val result = service.fetchModels(url, "test-key", ProviderType.OPENAI, useFullUrl = true).getOrThrow()
            assertEquals(listOf("next-model"), result.models)
            result.debugInfo
        } else {
            service.testModel(url, "test-key", ProviderType.OPENAI, true, false, "test-model")
        }

    private fun assertOriginalCancellation(expected: CancellationException, actual: CancellationException) {
        assertEquals(expected.message, actual.message)
        assertTrue(generateSequence<Throwable>(actual) { it.cause }.any { it === expected })
    }

    @Test(timeout = 15_000)
    fun fetchCancellationWhileWaitingForHeadersClosesSocketAndReleasesNextRequest() = runBlocking {
        assertLoopbackCancellation(fetch = true, headers = true)
    }

    @Test(timeout = 15_000)
    fun fetchCancellationDuringBodyReadClosesBodyAndReleasesNextRequest() = runBlocking {
        assertLoopbackCancellation(fetch = true, headers = false)
    }

    @Test(timeout = 15_000)
    fun testCancellationWhileWaitingForHeadersClosesSocketAndReleasesNextRequest() = runBlocking {
        assertLoopbackCancellation(fetch = false, headers = true)
    }

    @Test(timeout = 15_000)
    fun testCancellationDuringBodyReadClosesBodyAndReleasesNextRequest() = runBlocking {
        assertLoopbackCancellation(fetch = false, headers = false)
    }

    private suspend fun assertLoopbackCancellation(fetch: Boolean, headers: Boolean) = kotlinx.coroutines.coroutineScope {
        LoopbackFixture(if (headers) Mode.STALL_HEADERS else Mode.STALL_BODY).use { fixture ->
            val service = ModelApiService(fixture.client, context())
            val limiter = ProviderRequestConcurrencyLimiter()
            val observed = CompletableDeferred<CancellationException>()
            val queued = CompletableDeferred<Unit>()
            val cancellation = CancellationException("cancel model request")
            val first = async {
                limiter.withPermit("same-provider", 1) {
                    try {
                        request(service, fixture.url, fetch)
                        fail("Cancelled request must not return a normal result")
                    } catch (error: CancellationException) {
                        observed.complete(error)
                        throw error
                    }
                }
            }
            withTimeout(5_000) {
                if (headers) fixture.firstAccepted.await() else fixture.firstBodyRead.await()
            }
            val next = async {
                limiter.withPermit("same-provider", 1, onQueued = { queued.complete(Unit) }) {
                    request(service, fixture.url, fetch)
                }
            }
            withTimeout(5_000) { queued.await() }
            assertEquals(1, fixture.requests.get())
            assertEquals(1, fixture.calls.size)
            assertFalse(next.isCompleted)
            first.cancel(cancellation)
            withTimeout(2_000) {
                first.join()
                fixture.firstDisconnected.await()
            }
            assertTrue(first.isCancelled)
            assertOriginalCancellation(cancellation, observed.await())
            assertTrue(fixture.calls.first().isCanceled())
            if (!headers) assertTrue(fixture.closedCalls.contains(fixture.calls.first()))
            val result = withTimeout(2_000) { next.await() }
            assertTrue(result.success)
            assertEquals(200, result.responseCode)
            assertEquals(fixture.url, result.requestUrl)
            assertEquals(LoopbackFixture.SUCCESS_BODY, result.responseBody)
            assertEquals(2, fixture.requests.get())
            assertEquals(2, fixture.calls.size)
            assertFalse(fixture.calls.last().isCanceled())
            fixture.checkFailure()
        }
    }

    @Test(timeout = 15_000)
    fun cancelInducedRetryableReadErrorPreservesCancellationForBothMethodsWithoutRetry() = runBlocking {
        for (fetch in listOf(true, false)) {
            val released = CountDownLatch(1)
            val body = CancellationBody(released)
            val calls = AtomicInteger()
            val call = AtomicReference<Call>()
            val client = OkHttpClient.Builder()
                .eventListener(object : EventListener() {
                    override fun canceled(call: Call) { released.countDown() }
                })
                .addInterceptor { chain ->
                    calls.incrementAndGet()
                    call.set(chain.call())
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body(body).build()
                }
                .build()
            try {
                val service = ModelApiService(client, context())
                val cancellation = CancellationException("cancel blocked read")
                val observed = CompletableDeferred<CancellationException>()
                val job = async {
                    try {
                        request(service, "http://127.0.0.1/", fetch)
                        fail("Cancelled read must not return a normal result")
                    } catch (error: CancellationException) {
                        observed.complete(error)
                        throw error
                    }
                }
                withContext(Dispatchers.IO) { assertTrue(body.entered.await(5, TimeUnit.SECONDS)) }
                job.cancel(cancellation)
                withTimeout(2_000) { job.join() }
                assertOriginalCancellation(cancellation, observed.await())
                assertTrue(call.get().isCanceled())
                assertTrue(body.closed.get())
                assertEquals(1, calls.get())
                assertTrue(job.isCancelled)
            } finally {
                released.countDown()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test(timeout = 10_000)
    fun explicitCancellationFromTransportIsNotWrappedEvenWhileCallerRemainsActive() = runBlocking {
        for (fetch in listOf(true, false)) {
            val cancellation = CancellationException("transport cancelled")
            val calls = AtomicInteger()
            val client = OkHttpClient.Builder().addInterceptor {
                calls.incrementAndGet()
                throw cancellation
            }.build()
            try {
                try {
                    request(ModelApiService(client, context()), "http://127.0.0.1/", fetch)
                    fail("Expected original cancellation")
                } catch (error: CancellationException) {
                    assertOriginalCancellation(cancellation, error)
                }
                currentCoroutineContext().ensureActive()
                assertEquals(1, calls.get())
            } finally {
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
        }
    }

    @Test(timeout = 10_000)
    fun ordinaryHttpErrorsKeepFullDebugInformationAndDoNotRetry() = runBlocking {
        LoopbackFixture(Mode.HTTP_ERROR).use { fixture ->
            val service = ModelApiService(fixture.client, context())
            val fetched = service.fetchModels(fixture.url, "test-key", ProviderType.OPENAI, true,
                mapOf("X-Test" to "custom"))
            val failure = fetched.exceptionOrNull() as FetchModelsException
            assertEquals("HTTP 503: upstream unavailable", failure.message)
            val debug = requireNotNull(failure.debugInfo)
            assertFalse(debug.success)
            assertEquals(503, debug.responseCode)
            assertEquals(fixture.url, debug.requestUrl)
            assertEquals("custom", debug.requestHeaders["X-Test"])
            assertEquals("upstream unavailable", debug.responseBody)
            assertEquals("upstream unavailable", debug.errorDetail)
            assertEquals("debug-value", debug.responseHeaders["X-Debug"])
            val tested = service.testModel(fixture.url, "test-key", ProviderType.OPENAI, true, false,
                "test-model", mapOf("X-Test" to "custom"))
            assertFalse(tested.success)
            assertEquals("HTTP 503: upstream unavailable", tested.message)
            assertEquals(503, tested.responseCode)
            assertEquals(fixture.url, tested.requestUrl)
            assertEquals("custom", tested.requestHeaders["X-Test"])
            assertTrue(tested.requestBody.contains("test-model"))
            assertEquals("upstream unavailable", tested.responseBody)
            assertEquals("upstream unavailable", tested.errorDetail)
            assertEquals(2, fixture.requests.get())
            assertEquals(2, fixture.calls.size)
            fixture.checkFailure()
        }
    }

    @Test(timeout = 10_000)
    fun ordinaryIoFailureKeepsOriginalDebugResultForBothMethods() = runBlocking {
        val calls = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor {
            calls.incrementAndGet()
            throw IOException("transport detail")
        }.build()
        try {
            val service = ModelApiService(client, context())
            val failure = service.fetchModels("http://127.0.0.1/", "test-key", ProviderType.OPENAI, true)
                .exceptionOrNull() as FetchModelsException
            assertEquals("transport detail", failure.message)
            val debug = requireNotNull(failure.debugInfo)
            assertEquals("transport detail", debug.message)
            assertEquals("http://127.0.0.1/", debug.requestUrl)
            assertTrue(debug.errorDetail.contains("java.io.IOException: transport detail"))
            val tested = service.testModel("http://127.0.0.1/", "test-key", ProviderType.OPENAI, true, false, "test-model")
            assertFalse(tested.success)
            assertEquals("transport detail", tested.message)
            assertEquals("http://127.0.0.1/", tested.requestUrl)
            assertTrue(tested.requestBody.contains("test-model"))
            assertTrue(tested.errorDetail.contains("java.io.IOException: transport detail"))
            assertEquals(2, calls.get())
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    private class CancellationBody(private val released: CountDownLatch) : ResponseBody() {
        val entered = CountDownLatch(1)
        val closed = AtomicBoolean()
        private val source = object : Source {
            override fun read(sink: Buffer, byteCount: Long): Long {
                entered.countDown()
                check(released.await(5, TimeUnit.SECONDS)) { "Cancellation must release blocked body read" }
                throw SocketTimeoutException("cancel-induced timeout")
            }
            override fun close() { closed.set(true) }
            override fun timeout(): Timeout = Timeout.NONE
        }.buffer()
        override fun contentType() = "application/json".toMediaType()
        override fun contentLength() = -1L
        override fun source(): BufferedSource = source
    }

    private enum class Mode { STALL_HEADERS, STALL_BODY, HTTP_ERROR }

    private class LoopbackFixture(private val mode: Mode) : Closeable {
        val firstAccepted = CompletableDeferred<Unit>()
        val firstBodyRead = CompletableDeferred<Unit>()
        val firstDisconnected = CompletableDeferred<Unit>()
        val calls = CopyOnWriteArrayList<Call>()
        val closedCalls = CopyOnWriteArrayList<Call>()
        val requests = AtomicInteger()
        private val closed = AtomicBoolean()
        private val failure = AtomicReference<Throwable?>()
        private val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }
        private val activeSocket = AtomicReference<java.net.Socket?>()
        val url = "http://127.0.0.1:${server.localPort}/model"
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .protocols(listOf(Protocol.HTTP_1_1))
            .retryOnConnectionFailure(false)
            .readTimeout(0, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .eventListenerFactory { call -> calls.add(call); object : EventListener() {} }
            .addInterceptor { chain ->
                val response = chain.proceed(chain.request())
                val delegate = requireNotNull(response.body)
                val observed = object : ResponseBody() {
                    private val source = object : ForwardingSource(delegate.source()) {
                        override fun read(sink: Buffer, byteCount: Long): Long {
                            if (chain.call() === calls.firstOrNull()) firstBodyRead.complete(Unit)
                            return super.read(sink, byteCount)
                        }
                        override fun close() {
                            try { super.close() } finally { closedCalls.add(chain.call()) }
                        }
                    }.buffer()
                    override fun contentType() = delegate.contentType()
                    override fun contentLength() = delegate.contentLength()
                    override fun source(): BufferedSource = source
                }
                response.newBuilder().body(observed).build()
            }
            .build()
        private val thread = Thread {
            try {
                while (!closed.get()) {
                    server.accept().use { socket ->
                        activeSocket.set(socket)
                        socket.soTimeout = 5_000
                        val reader = socket.getInputStream().bufferedReader(Charsets.US_ASCII)
                        val headers = mutableListOf<String>()
                        while (true) {
                            val line = reader.readLine() ?: error("Request ended before headers")
                            if (line.isEmpty()) break
                            headers.add(line)
                        }
                        var remaining = headers.firstOrNull { it.startsWith("Content-Length:", true) }
                            ?.substringAfter(':')?.trim()?.toInt() ?: 0
                        while (remaining > 0) {
                            val count = reader.read(CharArray(remaining))
                            check(count > 0)
                            remaining -= count
                        }
                        val index = requests.incrementAndGet()
                        if (index == 1 && mode != Mode.HTTP_ERROR) {
                            firstAccepted.complete(Unit)
                            if (mode == Mode.STALL_BODY) {
                                socket.getOutputStream().apply {
                                    write("HTTP/1.1 200 OK\r\nContent-Length: 1000\r\nContent-Type: application/json\r\n\r\n"
                                        .toByteArray(Charsets.US_ASCII))
                                    flush()
                                }
                            }
                            try { check(reader.read() == -1) } catch (_: SocketException) {}
                            firstDisconnected.complete(Unit)
                        } else {
                            val body = if (mode == Mode.HTTP_ERROR) "upstream unavailable" else SUCCESS_BODY
                            val status = if (mode == Mode.HTTP_ERROR) "503 Unavailable" else "200 OK"
                            socket.getOutputStream().apply {
                                write(("HTTP/1.1 $status\r\nContent-Type: application/json\r\n" +
                                    "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n" +
                                    "X-Debug: debug-value\r\nConnection: close\r\n\r\n$body").toByteArray(Charsets.UTF_8))
                                flush()
                            }
                        }
                    }
                    activeSocket.set(null)
                }
            } catch (error: Throwable) {
                if (!closed.get()) {
                    failure.set(error)
                    firstAccepted.completeExceptionally(error)
                    firstBodyRead.completeExceptionally(error)
                    firstDisconnected.completeExceptionally(error)
                }
            }
        }.apply { isDaemon = true; name = "model-api-test-http1"; start() }

        fun checkFailure() { failure.get()?.let { throw AssertionError("Loopback fixture failed", it) } }

        override fun close() {
            closed.set(true)
            client.dispatcher.cancelAll()
            activeSocket.get()?.close()
            server.close()
            thread.join(1_000)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }

        companion object {
            const val SUCCESS_BODY = "{\"data\":[{\"id\":\"next-model\"}]}"
        }
    }
}
