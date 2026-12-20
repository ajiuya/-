package com.aicode.feature.agent.data.remote

import com.aicode.core.net.AppProxy
import com.aicode.core.net.LoopbackProxy
import com.aicode.core.net.ModelHttpRequest
import com.aicode.core.net.ModelTraffic
import com.aicode.core.net.RouteEventListener
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.internal.http2.ErrorCode
import okhttp3.internal.http2.Http2Stream
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.mockwebserver.internal.duplex.DuplexResponseBody
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProviderHttpCallFactoryTest {
    private var now = TimeUnit.MINUTES.toNanos(10)
    private var rewriteTo: HttpUrl? = null
    private val servers = mutableListOf<MockWebServer>()
    private val client = OkHttpClient.Builder()
        .sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager)
        .proxy(Proxy.NO_PROXY)
        .retryOnConnectionFailure(false)
        .callTimeout(8, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request().newBuilder().header("X-Provider-Hook", "observed")
            rewriteTo?.let { request.url(it) }
            chain.proceed(request.build())
        }
        .build()
    private val factory = ProviderHttpCallFactory(client, mayRewriteUrl = { rewriteTo != null }, nanoTime = { now })

    @After
    fun tearDown() {
        client.connectionPool.evictAll()
        client.dispatcher.executorService.shutdown()
        servers.forEach(MockWebServer::close)
    }

    @Test(timeout = 20_000)
    fun isolatedModelPoolsFollowCoroutineDispatchAndEvictOnlyTheirOwnIdleSockets() = runBlocking {
        val origin = server()
        val endpoint = origin.url("/v1/model")
        val sockets = mutableListOf<Socket>()
        val observed = client.newBuilder().addNetworkInterceptor { chain ->
            assertTrue(client.dispatcher.runningCalls().contains(chain.call()))
            sockets += requireNotNull(chain.connection()).socket()
            chain.proceed(chain.request())
        }.build()
        val calls = ProviderHttpCallFactory(observed, mayRewriteUrl = { rewriteTo != null })
        val token = Any()
        val request = Request.Builder().url(endpoint).tag(token).post(modelBody.toRequestBody()).build()
        fun post(sequence: Int, isolated: Boolean, model: Boolean = true): Socket {
            origin.enqueue(MockResponse().setBody("reply"))
            val call = if (model) calls.newCall(request) else observed.newCall(request)
            assertSame(token, call.request().tag())
            assertEquals(model, call.request().tag(ModelHttpRequest::class.java) != null)
            assertEquals(isolated, call.request().tag(ModelHttpRequest.Isolated::class.java) != null)
            call.execute().use { response ->
                assertEquals(Protocol.HTTP_2, response.protocol)
                assertEquals("reply", response.body!!.string())
            }
            val recorded = takeRequest(origin)
            assertEquals(sequence, recorded.sequenceNumber)
            assertEquals((rewriteTo ?: endpoint).encodedPath, recorded.path)
            assertEquals("observed", recorded.getHeader("X-Provider-Hook"))
            return sockets.last()
        }

        val main = post(0, isolated = false)
        val first = SubagentHttpPool().use { a ->
            withContext(a.context) {
                val socket = withContext(Dispatchers.IO) { post(0, isolated = true) }
                assertNotSame(main, socket)
                assertSame(main, post(1, isolated = false, model = false))
                val second = SubagentHttpPool().use { b ->
                    withContext(b.context + Dispatchers.IO) { post(0, isolated = true) }
                }
                assertNotSame(main, second)
                assertNotSame(socket, second)
                assertTrue(second.isClosed)
                assertFalse(socket.isClosed)
                rewriteTo = origin.url("/hook/model")
                assertSame(socket, post(1, isolated = true))
                socket
            }
        }
        assertTrue(first.isClosed)
        assertFalse(main.isClosed)
        rewriteTo = null
        assertSame(main, withContext(Dispatchers.IO) { post(2, isolated = false) })
        assertEquals(6, origin.requestCount)
    }

    @Test(timeout = 30_000)
    fun isolatedRunNeverReusesAnIdleSocketFromThePreviousEmbeddedRoute() = runBlocking {
        val origin = server()
        val endpoint = origin.url("/v1/model").newBuilder().host("model.example.test").build()
        val previous = AppProxy.embedded
        val proxies = mutableListOf<Proxy>()
        val routed = client.newBuilder().proxy(null).proxySelector(AppProxy.selector)
            .addNetworkInterceptor { chain ->
                proxies += requireNotNull(chain.connection()).route().proxy
                chain.proceed(chain.request())
            }.build()
        val calls = ProviderHttpCallFactory(routed)
        val request = Request.Builder().url(endpoint).post(modelBody.toRequestBody()).build()
        try {
            SubagentHttpPool().use { child ->
                withContext(child.context + Dispatchers.IO) {
                    var pending: Call? = null
                    repeat(2) {
                        val route = LoopbackProxy.allocate()
                        AppProxy.embedded = route
                        routed.connectionPool.evictAll()
                        pending?.let { delayed ->
                            assertThrows(java.net.ProtocolException::class.java) { delayed.execute().close() }
                            assertEquals(2, origin.requestCount)
                        }
                        tunnel(route, origin, 1) {
                            repeat(2) { index ->
                                origin.enqueue(MockResponse().setBody("ok"))
                                calls.newCall(request).execute().use { assertEquals("ok", it.body!!.string()) }
                                assertSame(route.socks, proxies.last())
                                assertEquals(index, takeRequest(origin).sequenceNumber)
                            }
                            if (pending == null) pending = calls.newCall(request)
                        }
                    }
                }
            }
            assertEquals(4, origin.requestCount)
        } finally {
            AppProxy.embedded = previous
        }
    }

    @Test(timeout = 20_000)
    fun isolatedResetAndPoolClosePreserveLiveMainAndSiblingStreamsWithoutReplay() = runBlocking {
        val origin = server()
        val endpoint = origin.url("/v1/model")
        val release = CountDownLatch(1)
        val streaming = object : DuplexResponseBody {
            override fun onRequest(request: RecordedRequest, http2Stream: Http2Stream) {
                http2Stream.getSink().buffer().use { sink ->
                    sink.writeUtf8("data: part\n").flush()
                    check(release.await(6, TimeUnit.SECONDS))
                    sink.writeUtf8("data: end\n")
                }
            }
        }
        SubagentHttpPool().use { sibling ->
            val main = modelCall(endpoint)
            val other = withContext(sibling.context + Dispatchers.IO) { modelCall(endpoint) }
            repeat(2) { origin.enqueue(MockResponse().setBody(streaming).removeHeader("Content-Length")) }
            main.execute().use { mainResponse ->
                other.execute().use { siblingResponse ->
                    val responses = listOf(mainResponse, siblingResponse)
                    try {
                        responses.forEach { response ->
                            assertEquals(Protocol.HTTP_2, response.protocol)
                            assertEquals("data: part", response.body!!.source().readUtf8LineStrict())
                            assertEquals(0, takeRequest(origin).sequenceNumber)
                        }
                        SubagentHttpPool().use { failing ->
                            withContext(failing.context + Dispatchers.IO) {
                                assertStreamReset(origin, endpoint, ErrorCode.PROTOCOL_ERROR)
                                assertEquals(3, origin.requestCount)
                                assertExchange(origin, endpoint, Protocol.HTTP_1_1)
                            }
                        }
                    } finally {
                        release.countDown()
                    }
                    responses.forEach { assertEquals("data: end\n", it.body!!.string()) }
                    assertFalse(main.isCanceled())
                    assertFalse(other.isCanceled())
                }
            }
        }
        assertEquals(4, origin.requestCount)
    }

    @Test(timeout = 20_000)
    fun protocolResetAffectsOnlyTheSameOriginForFiveMinutesWithoutReplayingThePost() {
        val origin = server()
        val otherPort = server()
        // MockWebServer.url 会反向解析监听地址，解析不到时与下方的 IP 变成同一来源。
        val endpoint = origin.url("/v1/model").newBuilder().host("localhost").build()
        assertExchange(origin, endpoint, Protocol.HTTP_2)
        assertStreamReset(origin, endpoint, ErrorCode.PROTOCOL_ERROR)
        assertEquals(2, origin.requestCount)

        assertExchange(origin, endpoint.newBuilder().encodedPath("/v1/stream").build(), Protocol.HTTP_1_1)
        assertExchange(otherPort, endpoint.newBuilder().port(otherPort.port).build(), Protocol.HTTP_2)
        assertExchange(origin, endpoint.newBuilder().host("127.0.0.1").build(), Protocol.HTTP_2)
        now += TimeUnit.MINUTES.toNanos(5) - 1L
        assertExchange(origin, endpoint, Protocol.HTTP_1_1)
        now += 2L
        assertExchange(origin, endpoint, Protocol.HTTP_2)
        assertEquals(6, origin.requestCount)
        assertEquals(1, otherPort.requestCount)
    }

    @Test(timeout = 20_000)
    fun protocolResetAfterAnEventIsPropagatedAndCoolsDownTheNextCall() {
        val origin = server()
        val endpoint = origin.url("/v1/stream")
        val reset = CountDownLatch(1)
        val events = object : DuplexResponseBody {
            override fun onRequest(request: RecordedRequest, http2Stream: Http2Stream) {
                val sink = http2Stream.getSink().buffer()
                sink.writeUtf8("data: partial\n\n").flush()
                check(reset.await(5, TimeUnit.SECONDS)) { "Client did not consume the event" }
                http2Stream.close(ErrorCode.PROTOCOL_ERROR, null)
            }
        }
        origin.enqueue(MockResponse().setBody(events).removeHeader("Content-Length").setHeader("Content-Type", "text/event-stream"))
        val call = modelCall(endpoint)
        try {
            call.execute().use { response ->
                assertEquals(Protocol.HTTP_2, response.protocol)
                val source = requireNotNull(response.body).source()
                assertEquals("data: partial", source.readUtf8LineStrict())
                assertEquals("", source.readUtf8LineStrict())
                reset.countDown()
                val error = assertThrows(IOException::class.java) { source.readByte() }
                assertEquals("stream was reset: PROTOCOL_ERROR", error.message)
            }
        } finally {
            reset.countDown()
        }
        assertFalse(call.isCanceled())
        assertEquals(endpoint.encodedPath, takeRequest(origin).path)
        assertEquals(1, origin.requestCount)
        assertExchange(origin, endpoint, Protocol.HTTP_1_1)
    }

    @Test(timeout = 20_000)
    fun callerCancellationAndRemoteCancelLeaveHttp2Available() {
        val origin = server()
        val endpoint = origin.url("/v1/model")
        assertStreamReset(origin, endpoint, ErrorCode.CANCEL)
        assertExchange(origin, endpoint, Protocol.HTTP_2)

        origin.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val call = modelCall(endpoint)
        val completion = CompletableFuture<IOException>()
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { completion.complete(e) }
            override fun onResponse(call: Call, response: Response) {
                response.close()
                completion.completeExceptionally(AssertionError("Cancelled request returned a response"))
            }
        })
        try {
            assertEquals(endpoint.encodedPath, takeRequest(origin).path)
        } finally {
            call.cancel()
        }
        completion.get(5, TimeUnit.SECONDS)
        assertTrue(call.isCanceled())
        assertExchange(origin, endpoint, Protocol.HTTP_2)
        assertEquals(4, origin.requestCount)
    }

    @Test(timeout = 20_000)
    fun truncatedHttpsHttp1BodyDoesNotCoolDownAnOriginThatCanThenNegotiateHttp2() {
        val origin = server(protocols = listOf(Protocol.HTTP_1_1))
        val endpoint = origin.url("/v1/model").newBuilder().host("127.0.0.1").build()
        origin.enqueue(MockResponse().setBody("short").setHeader("Content-Length", "100").setSocketPolicy(SocketPolicy.DISCONNECT_AT_END))
        modelCall(endpoint).execute().use { response ->
            assertEquals(Protocol.HTTP_1_1, response.protocol)
            val error = assertThrows(IOException::class.java) { requireNotNull(response.body).string() }
            assertTrue(error.toString(), error.message.orEmpty().contains("unexpected end of stream"))
        }
        assertEquals(endpoint.encodedPath, takeRequest(origin).path)
        origin.protocols = negotiatedProtocols
        assertExchange(origin, endpoint, Protocol.HTTP_2)
        assertEquals(2, origin.requestCount)
    }

    @Test(timeout = 20_000)
    fun activeUrlHookUsesNormalNegotiationAndHttp505ReleasesTheAffectedOrigin() {
        val origin = server()
        val hookTarget = server()
        val endpoint = origin.url("/v1/model")
        assertStreamReset(origin, endpoint, ErrorCode.PROTOCOL_ERROR)
        rewriteTo = hookTarget.url("/hook/model")
        assertExchange(hookTarget, endpoint, Protocol.HTTP_2, receivedPath = "/hook/model")
        assertEquals(1, origin.requestCount)

        rewriteTo = null
        assertExchange(origin, endpoint, Protocol.HTTP_1_1, code = 505)
        assertEquals(2, origin.requestCount)
        assertExchange(origin, endpoint, Protocol.HTTP_2)
        assertEquals(3, origin.requestCount)
        assertEquals(1, hookTarget.requestCount)
    }

    @Test(timeout = 20_000)
    fun resetWhileReadingAnIsolatedHttpErrorDoesNotSignalEmbeddedFailure() {
        val origin = server()
        val url = origin.url("/v1/model").newBuilder().host("model.example.test").build()
        val proxy = LoopbackProxy.allocate()
        val previous = AppProxy.embedded
        val traffic = ModelTraffic { now }
        var checks = 0
        traffic.watch(proxy) { checks++ }
        val routed = client.newBuilder().proxy(null).proxySelector(AppProxy.selector)
            .eventListenerFactory { RouteEventListener(traffic) }.build()
        val calls = ProviderHttpCallFactory(routed)
        val reset = CountDownLatch(1)
        val failure = object : DuplexResponseBody {
            override fun onRequest(request: RecordedRequest, http2Stream: Http2Stream) {
                http2Stream.getSink().buffer().writeUtf8("error\n").flush()
                check(reset.await(5, TimeUnit.SECONDS))
                http2Stream.close(ErrorCode.CANCEL, null)
            }
        }
        origin.enqueue(MockResponse().setResponseCode(503).setBody(failure).removeHeader("Content-Length"))
        try {
            AppProxy.embedded = proxy
            tunnel(proxy, origin, 1) {
                SubagentHttpPool().use { pool ->
                    runBlocking(pool.context) {
                        val call = calls.newCall(Request.Builder().url(url).post(modelBody.toRequestBody()).build())
                        call.execute().use { response ->
                            assertEquals(503, response.code)
                            assertEquals(Protocol.HTTP_2, response.protocol)
                            assertFalse(traffic.reserveChange(proxy))
                            val source = response.body!!.source()
                            assertEquals("error", source.readUtf8LineStrict())
                            reset.countDown()
                            val error = assertThrows(IOException::class.java) { source.readByte() }
                            assertEquals("stream was reset: CANCEL", error.message)
                        }
                        assertFalse(call.isCanceled())
                    }
                }
            }
            assertEquals(1, origin.requestCount)
            assertEquals(0, checks)
            assertTrue(traffic.reserveChange(proxy))
        } finally {
            reset.countDown()
            AppProxy.embedded = previous
        }
    }

    @Test(timeout = 30_000)
    fun sharedEmbeddedStreamCancelChecksOnceAndOnlyNewCallsOnThatRouteUseHttp1() {
        val origin = server()
        val url = origin.url("/v1/model").newBuilder().host("model.example.test").build()
        val proxy = LoopbackProxy.allocate()
        val previous = AppProxy.embedded
        val traffic = ModelTraffic { now }
        var checks = 0
        traffic.watch(proxy) { checks++ }
        val routed = client.newBuilder().proxy(null).proxySelector(AppProxy.selector)
            .eventListenerFactory { RouteEventListener(traffic) }.build()
        val factory = ProviderHttpCallFactory(routed, nanoTime = { now })
        fun model() = factory.newCall(Request.Builder().url(url).post(modelBody.toRequestBody()).build())
        val release = CountDownLatch(1)
        val partial = object : DuplexResponseBody {
            override fun onRequest(request: RecordedRequest, http2Stream: Http2Stream) {
                http2Stream.getSink().buffer().writeUtf8("data: part\n\n").flush()
                check(release.await(8, TimeUnit.SECONDS))
                http2Stream.close(ErrorCode.CANCEL, null)
            }
        }
        try {
            AppProxy.embedded = proxy
            tunnel(proxy, origin, 2) {
                repeat(2) { origin.enqueue(MockResponse().setBody(partial).removeHeader("Content-Length")) }
                val calls = listOf(model(), model())
                val responses = calls.map { it.execute() }
                try {
                    responses.forEach {
                        assertEquals(Protocol.HTTP_2, it.protocol)
                        assertEquals("data: part", it.body!!.source().readUtf8LineStrict())
                    }
                    assertFalse(traffic.reserveChange(proxy))
                    release.countDown()
                    responses.forEach { response ->
                        val error = assertThrows(IOException::class.java) { response.body!!.string() }
                        assertEquals("stream was reset: CANCEL", error.message)
                    }
                    assertTrue(calls.none { it.isCanceled() })
                    assertEquals(2, origin.requestCount)
                    assertEquals(1, checks)
                    assertEquals(listOf(0, 1), List(2) { takeRequest(origin).sequenceNumber })
                } finally {
                    release.countDown()
                    responses.forEach { it.close() }
                }
                origin.enqueue(MockResponse().setBody("ok"))
                model().execute().use { assertEquals(Protocol.HTTP_1_1, it.protocol) }
                assertEquals(3, origin.requestCount)
            }
            val next = LoopbackProxy.allocate()
            AppProxy.embedded = next
            traffic.watch(next) { checks++ }
            routed.connectionPool.evictAll()
            tunnel(next, origin, 1) {
                origin.enqueue(MockResponse().setBody("ok"))
                model().execute().use { assertEquals(Protocol.HTTP_2, it.protocol) }
            }
            assertEquals(4, origin.requestCount)
            assertEquals(1, checks)
        } finally {
            release.countDown()
            AppProxy.embedded = previous
            routed.connectionPool.evictAll()
        }
    }

    private fun tunnel(proxy: LoopbackProxy, server: MockWebServer, count: Int, block: () -> Unit) {
        val loopback = InetAddress.getByName(LoopbackProxy.HOST)
        ServerSocket(proxy.socksPort, count, loopback).use { listener ->
            listener.soTimeout = 10_000
            val accepted = CompletableFuture.runAsync {
                repeat(count) {
                    val clientSocket = listener.accept()
                    clientSocket.soTimeout = 10_000
                    val input = DataInputStream(clientSocket.getInputStream())
                    val output = clientSocket.getOutputStream()
                    fun field() = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
                    assertEquals(5, input.readUnsignedByte())
                    field()
                    output.write(byteArrayOf(5, 0))
                    assertEquals(0x05010003, input.readInt())
                    assertEquals("model.example.test", field().decodeToString())
                    assertEquals(server.port, input.readUnsignedShort())
                    val local = Socket(Proxy.NO_PROXY).apply { connect(java.net.InetSocketAddress(loopback, server.port)) }
                    output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 80))
                    for ((from, to) in listOf(clientSocket to local, local to clientSocket)) {
                        thread(isDaemon = true) {
                            try { from.getInputStream().copyTo(to.getOutputStream()) }
                            catch (_: IOException) { }
                            finally { from.close(); to.close() }
                        }
                    }
                }
            }
            block()
            accepted.get(10, TimeUnit.SECONDS)
        }
    }

    private fun server(protocols: List<Protocol> = negotiatedProtocols): MockWebServer = MockWebServer().apply {
        this.protocols = protocols
        dispatcher = QueueDispatcher().apply { setFailFast(true) }
        useHttps(serverTls.sslSocketFactory(), false)
        start(InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
        servers.add(this)
    }

    private fun modelCall(url: HttpUrl): Call = factory.newCall(
        Request.Builder().url(url).post(modelBody.toRequestBody("application/json".toMediaType())).build()
    )

    private fun assertStreamReset(server: MockWebServer, url: HttpUrl, code: ErrorCode) {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.RESET_STREAM_AT_START).setHttp2ErrorCode(code.httpCode))
        val call = modelCall(url)
        val error = assertThrows(IOException::class.java) { call.execute().use { } }
        assertEquals("stream was reset: $code", error.message)
        assertFalse(call.isCanceled())
        takeRequest(server)
    }

    private fun assertExchange(
        server: MockWebServer,
        url: HttpUrl,
        protocol: Protocol,
        code: Int = 200,
        receivedPath: String = url.encodedPath
    ) {
        server.enqueue(MockResponse().setResponseCode(code).setBody("reply"))
        modelCall(url).execute().use { response ->
            assertEquals(code, response.code)
            assertEquals(protocol, response.protocol)
            assertEquals("reply", requireNotNull(response.body).string())
        }
        val received = takeRequest(server)
        assertEquals(receivedPath, received.path)
        assertEquals("POST", received.method)
        assertEquals(modelBody, received.body.readUtf8())
        assertEquals("observed", received.getHeader("X-Provider-Hook"))
    }

    private fun takeRequest(server: MockWebServer): RecordedRequest =
        checkNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "No request recorded on port ${server.port}" }

    private companion object {
        const val modelBody = """{"model":"local","stream":true}"""
        val negotiatedProtocols = listOf(Protocol.HTTP_2, Protocol.HTTP_1_1)
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName("localhost")
            .addSubjectAlternativeName("model.example.test")
            .addSubjectAlternativeName("127.0.0.1").build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
    }
}
