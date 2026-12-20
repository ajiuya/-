package com.aicode.core.net

import android.content.Context
import android.content.SharedPreferences
import com.aicode.feature.settings.data.remote.XrayProbe
import com.aicode.feature.settings.data.remote.measureXrayLatency
import com.aicode.feature.settings.data.repository.ProviderProxyEntry
import com.aicode.feature.settings.data.repository.ProviderProxyRegistry
import com.aicode.feature.settings.data.repository.ProxySettingsRepository
import com.aicode.feature.settings.domain.model.ProxyType
import io.mockk.every
import io.mockk.mockk
import java.io.DataInputStream
import java.io.InterruptedIOException
import java.net.Authenticator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LoopbackProxyTest {
    private val contextField = AppProxy::class.java.getDeclaredField("appContext").apply { isAccessible = true }
    private val registryField = AppProxy::class.java.getDeclaredField("providerRegistry").apply { isAccessible = true }
    private val previousContext = contextField.get(AppProxy)
    private val previousRegistry = registryField.get(AppProxy)
    private val previousProxy = AppProxy.embedded
    private val previousSelector = java.net.ProxySelector.getDefault()
    // Android 编译桩只公开 setDefault，测试运行的 JDK 17 还提供读取原值的 API。
    private val previousAuthenticator = Authenticator::class.java.getMethod("getDefault").invoke(null) as Authenticator?
    private val context = mockk<Context>()
    private val proxy = LoopbackProxy.allocate()
    private val endpoint = URI("https://node.example.test/v1/models")

    @Before
    fun setUp() {
        val prefs = mockk<SharedPreferences>()
        every { context.getSharedPreferences(ProxySettingsRepository.PREFS_NAME, Context.MODE_PRIVATE) } returns prefs
        every { prefs.getString(any(), any()) } answers { secondArg() }
        every { prefs.getBoolean("enabled", false) } returns true
        every { prefs.getString("host", any()) } returns "127.0.0.1"
        every { prefs.getInt("port", 0) } returns 7890
        every { prefs.getString("no_proxy", any()) } returns "localhost,127.0.0.1,*.direct.test"
        every { context.applicationContext } returns context
        AppProxy.applyGlobal(context)
        registryField.set(AppProxy, null)
        AppProxy.embedded = proxy
    }

    @After
    fun restore() {
        Authenticator.setDefault(previousAuthenticator)
        java.net.ProxySelector.setDefault(previousSelector)
        AppProxy.embedded = previousProxy
        contextField.set(AppProxy, previousContext)
        registryField.set(AppProxy, previousRegistry)
    }

    @Test
    fun routeEvidenceRejectsEqualExternalProxiesOverridesBypassAndOldInstances() {
        val url = Request.Builder().url(endpoint.toString()).build().url
        assertTrue(AppProxy.actualEmbedded(url, proxy.socks) === proxy)
        assertNull(AppProxy.actualEmbedded(url, Proxy(Proxy.Type.SOCKS, proxy.socks.address())))
        assertNull(AppProxy.actualEmbedded(url, Proxy.NO_PROXY))
        assertNull(AppProxy.actualEmbedded(url.newBuilder().host("api.direct.test").build(), proxy.socks))
        val registry = mockk<ProviderProxyRegistry>()
        every { registry.findByUrl(any(), any()) } returns ProviderProxyEntry(
            "provider", ProxyType.SOCKS5, LoopbackProxy.HOST, proxy.socksPort, "", ""
        )
        AppProxy.registerProviderProxyRegistry(registry)
        assertNull(AppProxy.actualEmbedded(url, proxy.socks))
        every { registry.findByUrl(any(), any()) } returns null
        AppProxy.embedded = LoopbackProxy.allocate()
        assertNull(AppProxy.actualEmbedded(url, proxy.socks))
    }

    @Test
    fun handshakeClosureSignalsOnlyForLiveUncancelledModels() {
        var signals = 0
        var now = 0L
        val traffic = ModelTraffic { now }
        traffic.watch(proxy) { signals++ }
        val client = OkHttpClient()
        fun fail(error: java.io.IOException, cancel: Boolean = false, model: Boolean = true, stale: Boolean = false) {
            val builder = Request.Builder().url(endpoint.toString())
            if (model) builder.tag(ModelHttpRequest::class.java, ModelHttpRequest)
            val call = client.newCall(builder.build())
            val listener = RouteEventListener(traffic)
            listener.callStart(call)
            listener.connectStart(call, java.net.InetSocketAddress.createUnresolved(endpoint.host, 443), proxy.socks)
            listener.secureConnectStart(call)
            if (cancel) call.cancel()
            if (stale) AppProxy.embedded = LoopbackProxy.allocate()
            listener.callFailed(call, error)
            now += TimeUnit.SECONDS.toNanos(11)
        }
        val closed = javax.net.ssl.SSLHandshakeException("connection closed")
        fail(closed)
        fail(closed, cancel = true)
        fail(closed, model = false)
        fail(javax.net.ssl.SSLHandshakeException("connection closed").apply {
            initCause(java.security.cert.CertificateException("untrusted"))
        })
        fail(closed, stale = true)
        assertEquals(1, signals)
        assertTrue(traffic.reserveChange(proxy))
    }

    @Test
    fun temporaryProxyRespectsBypassAndProviderAndLeavesManualConfigurationUntouched() {
        assertEquals(Proxy.Type.SOCKS, AppProxy.selector.select(endpoint).single().type())
        assertEquals(proxy.socks, AppProxy.selector.select(endpoint).single())
        assertEquals(proxy.socks, AppProxy.selector.select(URI("wss://node.example.test/v1/")).single())
        assertEquals(proxy.http, AppProxy.selector.select(URI("http://node.example.test/")).single())
        assertEquals(Proxy.NO_PROXY, AppProxy.selector.select(URI("http://127.0.0.1:18913/v1")).single())
        assertEquals(Proxy.NO_PROXY, AppProxy.selector.select(URI("https://localhost/")).single())
        assertEquals(Proxy.NO_PROXY, AppProxy.selector.select(URI("https://api.direct.test/")).single())
        val registry = mockk<ProviderProxyRegistry>()
        every { registry.findByUrl(any(), any()) } returns null
        every { registry.findByUrl(endpoint.host, endpoint.path) } returns ProviderProxyEntry(
            "provider", ProxyType.SOCKS5, "127.0.0.1", 7891, "", ""
        )
        AppProxy.registerProviderProxyRegistry(registry)
        val provider = AppProxy.selector.select(endpoint).single()
        assertEquals(Proxy.Type.SOCKS, provider.type())
        assertEquals(7891, (provider.address() as InetSocketAddress).port)
        val other = endpoint.resolve("/elsewhere")
        assertEquals(proxy.socks, AppProxy.selector.select(other).single())
        AppProxy.embedded = null
        assertEquals(7890, (AppProxy.selector.select(other).single().address() as InetSocketAddress).port)
        assertEquals("http://127.0.0.1:7890", AppProxy.proxyEnv(context)["HTTP_PROXY"])
    }

    @Test
    fun recoveryKeepsGlobalTrafficOnLocalEndpointWithoutOverridingExceptions() {
        val registry = mockk<ProviderProxyRegistry>()
        every { registry.findByUrl(any(), any()) } returns null
        every { registry.findByUrl(endpoint.host, endpoint.path) } returns ProviderProxyEntry(
            "provider", ProxyType.SOCKS5, "127.0.0.1", 7891, "", ""
        )
        AppProxy.registerProviderProxyRegistry(registry)
        AppProxy.embedded = LoopbackProxy.unavailable
        val other = endpoint.resolve("/elsewhere")
        for (uri in listOf(other, URI("http://node.example.test/"), URI("wss://node.example.test/"))) {
            val route = AppProxy.selector.select(uri).single()
            assertNotEquals(Proxy.NO_PROXY, route)
            val address = route.address() as InetSocketAddress
            assertTrue(address.address.isLoopbackAddress)
            assertEquals(0, address.port)
        }
        assertEquals(0, URI(AppProxy.proxyEnv(context).getValue("ALL_PROXY")).port)
        assertEquals(Proxy.NO_PROXY, AppProxy.selector.select(URI("https://api.direct.test/")).single())
        assertEquals(Proxy.NO_PROXY, AppProxy.selector.select(URI("http://localhost/")).single())
        assertEquals(7891, (AppProxy.selector.select(endpoint).single().address() as InetSocketAddress).port)
        AppProxy.embedded = null
        assertEquals(7890, (AppProxy.selector.select(other).single().address() as InetSocketAddress).port)
    }

    @Test
    fun embeddedRoutingBypassesLocalGatewaysAndRespectsImplicitHttpsPorts() {
        val prefs = context.getSharedPreferences(ProxySettingsRepository.PREFS_NAME, Context.MODE_PRIVATE)
        every { prefs.getString("no_proxy", any()) } returns "node.example.test:443"
        assertEquals(Proxy.NO_PROXY, AppProxy.selector.select(endpoint).single())
        assertEquals(Proxy.NO_PROXY, AppProxy.selector.select(URI("http://127.0.0.1:18913/")).single())
        assertEquals(Proxy.NO_PROXY, AppProxy.selector.select(URI("https://[::1]:18913/")).single())
        assertEquals(Proxy.NO_PROXY, AppProxy.selector.select(URI("https://localhost:18913/")).single())
        assertEquals(proxy.socks, AppProxy.selector.select(URI("https://node.example.test:8443/")).single())
    }

    @Test
    fun containerUsesAuthenticatedHttpAndSocksOnSeparateLoopbackPorts() {
        val env = AppProxy.proxyEnv(context)
        assertNotEquals(proxy.httpPort, proxy.socksPort)
        assertTrue(proxy.password != LoopbackProxy.allocate().password)
        for (key in listOf("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY")) {
            val uri = URI(env.getValue(key))
            assertEquals("127.0.0.1", uri.host)
            assertEquals(if (key == "ALL_PROXY") proxy.socksPort else proxy.httpPort, uri.port)
            assertEquals(if (key == "ALL_PROXY") "socks5h" else "http", uri.scheme)
            assertTrue(uri.userInfo == "${proxy.username}:${proxy.password}")
            assertTrue(env[key] == env[key.lowercase()])
        }
        assertEquals("localhost,127.0.0.1,*.direct.test", env["NO_PROXY"])
        assertEquals(env["NO_PROXY"], env["no_proxy"])
        assertFalse(proxy.toString().contains(proxy.password))
    }

    @Test
    fun gitHttpsUsesTheCapturedSocksEndpointWithoutChangingTerminalsOrManualProxies() {
        val terminal = AppProxy.proxyEnv(context)
        AppProxy.embedded = null
        val git = AppProxy.forLocalGit(terminal)
        assertTrue(git["HTTPS_PROXY"] == terminal["ALL_PROXY"] && git["https_proxy"] == terminal["ALL_PROXY"])
        assertTrue(git["HTTP_PROXY"] == terminal["HTTP_PROXY"] && terminal["HTTPS_PROXY"] == terminal["HTTP_PROXY"])
        assertEquals(terminal["NO_PROXY"], git["NO_PROXY"])
        assertEquals(terminal["no_proxy"], git["no_proxy"])
        val manual = AppProxy.proxyEnv(context)
        assertEquals(manual, AppProxy.forLocalGit(manual))
        val socksOnly = mapOf("ALL_PROXY" to "socks5h://127.0.0.1:7891")
        assertEquals(socksOnly, AppProxy.forLocalGit(socksOnly))
        val mixed = manual + socksOnly
        assertEquals(mixed, AppProxy.forLocalGit(mixed))
        val custom = terminal + ("https_proxy" to "http://127.0.0.1:7891")
        assertTrue(custom == AppProxy.forLocalGit(custom))
    }

    @Test(timeout = 5000)
    fun readinessRequiresBothListenersAndSocksPasswordNegotiation() = runBlocking {
        val loopback = InetAddress.getByName(LoopbackProxy.HOST)
        ServerSocket(proxy.httpPort, 1, loopback).use {
            try {
                proxy.awaitReady(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(80))
                throw AssertionError("The SOCKS listener is not ready")
            } catch (_: SocketTimeoutException) { }
        }
        ServerSocket(proxy.httpPort, 1, loopback).use {
            ServerSocket(proxy.socksPort, 1, loopback).use { server ->
                val reply = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        socket.soTimeout = 1000
                        val hello = ByteArray(3)
                        DataInputStream(socket.getInputStream()).readFully(hello)
                        assertTrue(hello.contentEquals(byteArrayOf(5, 1, 2)))
                        socket.getOutputStream().write(byteArrayOf(5, 2))
                        assertEquals(-1, socket.getInputStream().read())
                    }
                }
                proxy.awaitReady(System.nanoTime() + TimeUnit.SECONDS.toNanos(2))
                reply.get(2, TimeUnit.SECONDS)
            }
        }
        Unit
    }

    @Test
    fun socksAuthenticationIsLimitedToTheActivePortOrTheSynchronousProbe() {
        fun auth(port: Int, host: String = LoopbackProxy.HOST) = Authenticator.requestPasswordAuthentication(
            host, InetAddress.getByName(LoopbackProxy.HOST), port, "SOCKS5", "", null
        )
        assertTrue(auth(proxy.socksPort)?.password?.concatToString() == proxy.password)
        assertNull(auth(proxy.httpPort))
        assertNull(auth(proxy.socksPort, "other.example.test"))
        AppProxy.embedded = null
        assertNull(auth(proxy.socksPort))
        try {
            AppProxy.withProbeAuthentication(proxy) {
                assertTrue(auth(proxy.socksPort)?.password?.concatToString() == proxy.password)
                assertNull(auth(proxy.httpPort))
                val nested = LoopbackProxy.allocate()
                AppProxy.withProbeAuthentication(nested) {
                    assertTrue(auth(nested.socksPort)?.password?.concatToString() == nested.password)
                }
                assertTrue(auth(proxy.socksPort)?.password?.concatToString() == proxy.password)
                assertNull(AppProxy.embedded)
                assertEquals(7890, (AppProxy.selector.select(endpoint).single().address() as InetSocketAddress).port)
                throw java.io.EOFException()
            }
        } catch (_: java.io.EOFException) { }
        assertNull(auth(proxy.socksPort))
    }

    @Test(timeout = 15000)
    fun okHttpSendsTheUnresolvedDomainToSocksAndVerifiesTlsOnTheSameSocket() {
        withSocksServer(endpoint, "204 No Content") { builder ->
            val client = builder.proxySelector(AppProxy.selector)
                .callTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false).build()
            client.newCall(Request.Builder().url(endpoint.toString()).build()).execute().use {
                assertEquals(204, it.code)
            }
        }
    }

    @Test(timeout = 15000)
    fun newConnectionUsesTheProviderPathAfterUrlRewriteAndCannotReuseItAcrossOrigins() {
        val registry = mockk<ProviderProxyRegistry>()
        every { registry.findByUrl(any(), any()) } returns null
        every { registry.findByUrl(endpoint.host, endpoint.path) } returns ProviderProxyEntry(
            "provider", ProxyType.SOCKS5, LoopbackProxy.HOST, proxy.socksPort, "", "", basePath = "/v1"
        )
        AppProxy.registerProviderProxyRegistry(registry)
        val other = LoopbackProxy.allocate()
        AppProxy.embedded = other
        val target = Request.Builder().url(endpoint.toString()).build()
        val origin = endpoint.resolve("/")
        AppProxy.withRequestUrl(target.url) {
            assertEquals(proxy.socks, AppProxy.selector.select(origin).single())
            assertEquals(other.socks, AppProxy.selector.select(URI("https://other.example.test/")).single())
            assertEquals(other.socks, AppProxy.selector.select(URI("https://${endpoint.host}:9443/")).single())
            assertEquals(other.socks, AppProxy.selector.select(origin.resolve("/another")).single())
        }
        assertEquals(other.socks, AppProxy.selector.select(origin).single())
        AppProxy.embedded = proxy
        every { registry.findByUrl(endpoint.host, "/") } returns ProviderProxyEntry(
            "fallback", ProxyType.HTTP, LoopbackProxy.HOST, other.httpPort, "", ""
        )
        withSocksServer(endpoint, "204 No Content") { builder ->
            val client = builder.proxySelector(AppProxy.selector)
                .callTimeout(5, TimeUnit.SECONDS).retryOnConnectionFailure(false)
                .addInterceptor { it.proceed(target) }
                .addInterceptor { chain -> AppProxy.withRequestUrl(chain.request().url) { chain.proceed(chain.request()) } }
                .build()
            client.newCall(Request.Builder().url("https://other.example.test/").build()).execute().use {
                assertEquals(204, it.code)
            }
        }
    }

    @Test(timeout = 15000)
    fun manualLatencyUsesHttpThroughAuthenticatedSocksAndRejectsRedirectsAndErrorPages() {
        AppProxy.embedded = null
        contextField.set(AppProxy, null)
        Authenticator.setDefault(null)
        AppProxy.installAuthenticator()
        val target = URI("http://connectivitycheck.gstatic.com/generate_204")
        assertEquals(target, URI(XrayProbe.LATENCY.url))
        val temporary = LoopbackProxy.allocateProbes(1).single()
        withSocksServer(target, "204 No Content", temporary) { builder ->
            val elapsed = runBlocking {
                temporary.awaitReady(System.nanoTime() + TimeUnit.SECONDS.toNanos(2))
                measureXrayLatency(temporary, 4000, XrayProbe.LATENCY, builder)
            }
            assertTrue(elapsed >= 1L)
        }
        for (status in listOf("302 Found\r\nLocation: ${AppProxy.PROBE_URL}", "200 OK", "503 Unavailable\r\nRetry-After: 0")) {
            withSocksServer(target, "$status\r\nContent-Length: 0") { builder ->
                try {
                    runBlocking { measureXrayLatency(proxy, 4000, XrayProbe.LATENCY, builder) }
                    throw AssertionError("Expected a rejected HTTP response")
                } catch (_: ProtocolException) { }
            }
        }
        assertNull(AppProxy.embedded)
    }

    @Test(timeout = 20000)
    fun concurrentManualChecksUseOnlyTheirOwnAuthenticatedSocksListener() = runBlocking {
        val routes = LoopbackProxy.allocateProbes(XrayProbe.LATENCY.batchSize)
        assertEquals(8, routes.map { it.socksPort }.distinct().size)
        val responses = routes.mapIndexed { index, route ->
            async(Dispatchers.IO) {
                val status = if (index % 2 == 0) "204 No Content" else "200 OK\r\nContent-Length: 0"
                var accepted = false
                withSocksServer(URI(XrayProbe.LATENCY.url), status, route) { builder ->
                    runBlocking {
                        route.awaitReady(System.nanoTime() + TimeUnit.SECONDS.toNanos(2))
                        accepted = try {
                            measureXrayLatency(route, 4000, XrayProbe.LATENCY, builder) >= 1L
                        } catch (_: ProtocolException) {
                            false
                        }
                    }
                }
                accepted
            }
        }.awaitAll()
        assertEquals(List(8) { it % 2 == 0 }, responses)
        assertTrue(AppProxy.embedded === proxy)
    }

    @Test(timeout = 10000)
    fun manualTestClosesAnAuthenticatedConnectionThatDoesNotReturnHeaders() {
        AppProxy.embedded = null
        withSocksServer(URI(XrayProbe.LATENCY.url), null) { builder ->
            try {
                runBlocking { measureXrayLatency(proxy, 1000, XrayProbe.LATENCY, builder) }
                throw AssertionError("Expected a timeout")
            } catch (_: InterruptedIOException) { }
        }
    }

    @Test(timeout = 15000)
    fun automaticRouteProbeAuthenticatesAndAcceptsOnlyTheFirst204() {
        AppProxy.embedded = null
        val target = URI(AppProxy.PROBE_URL)
        assertEquals("https", target.scheme)
        assertEquals(target, URI(XrayProbe.ROUTE.url))
        withSocksServer(target, "204 No Content") { builder ->
            assertTrue(runBlocking { measureXrayLatency(proxy, 4000, XrayProbe.ROUTE, builder) } >= 1L)
        }
        withSocksServer(target, "503 Unavailable\r\nRetry-After: 0\r\nContent-Length: 0") { builder ->
            try {
                runBlocking { measureXrayLatency(proxy, 4000, XrayProbe.ROUTE, builder) }
                throw AssertionError("503 must not count as a successful probe")
            } catch (_: ProtocolException) { }
        }
        assertNull(AppProxy.embedded)
    }

    private fun withSocksServer(
        target: URI, status: String?, proxy: LoopbackProxy = this.proxy, exchange: (OkHttpClient.Builder) -> Unit
    ) {
        val certificate = HeldCertificate.Builder().addSubjectAlternativeName(target.host).build()
        val serverTls = HandshakeCertificates.Builder().heldCertificate(certificate).build()
        val clientTls = HandshakeCertificates.Builder().addTrustedCertificate(certificate.certificate).build()
        ServerSocket(proxy.socksPort, 1, InetAddress.getByName(LoopbackProxy.HOST)).use { listener ->
            val handled = CompletableFuture.runAsync {
                if (proxy.httpPort == 0) listener.accept().use { readiness ->
                    readiness.soTimeout = 2000
                    val input = DataInputStream(readiness.getInputStream())
                    val hello = ByteArray(3).also(input::readFully)
                    assertTrue(hello.contentEquals(byteArrayOf(5, 1, 2)))
                    readiness.getOutputStream().write(byteArrayOf(5, 2))
                    assertEquals(-1, input.read())
                }
                listener.accept().use { socket ->
                    socket.soTimeout = 4000
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    fun field() = ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
                    assertEquals(5, input.readUnsignedByte())
                    assertTrue(2.toByte() in field())
                    output.write(byteArrayOf(5, 2))
                    assertEquals(1, input.readUnsignedByte())
                    assertTrue(field().decodeToString() == proxy.username)
                    assertTrue(field().decodeToString() == proxy.password)
                    output.write(byteArrayOf(1, 0))
                    assertEquals(0x05010003, input.readInt())
                    assertEquals(target.host, field().decodeToString())
                    assertEquals(if (target.scheme == "https") 443 else 80, input.readUnsignedShort())
                    output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 80))
                    val connection = if (target.scheme == "https") {
                        (serverTls.sslSocketFactory().createSocket(socket, target.host, 443, true) as SSLSocket)
                            .apply { useClientMode = false }
                    } else socket
                    connection.use { stream ->
                        val lines = stream.getInputStream().bufferedReader()
                        assertEquals("GET ${target.path} HTTP/1.1", lines.readLine())
                        while (true) {
                            val header = requireNotNull(lines.readLine())
                            if (header.isEmpty()) break
                            assertFalse(header.startsWith("Proxy-Authorization:", ignoreCase = true))
                            assertFalse(header.startsWith("Authorization:", ignoreCase = true))
                            assertFalse(header.startsWith("Cookie:", ignoreCase = true))
                        }
                        if (status == null) {
                            assertEquals(-1, lines.read())
                        } else {
                            stream.getOutputStream().write("HTTP/1.1 $status\r\nConnection: close\r\n\r\n".encodeToByteArray())
                        }
                    }
                }
            }
            exchange(OkHttpClient.Builder().sslSocketFactory(clientTls.sslSocketFactory(), clientTls.trustManager))
            handled.get(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun connectChallengeUsesTheProviderOfTheCurrentPathOnTheExactPort() {
        val registry = mockk<ProviderProxyRegistry>()
        every { registry.findByUrl(any(), any()) } returns null
        every { registry.findByUrl(endpoint.host, endpoint.path) } returns ProviderProxyEntry(
            "provider", ProxyType.HTTP, LoopbackProxy.HOST, 7891, "fixture", "synthetic", basePath = "/v1"
        )
        AppProxy.registerProviderProxyRegistry(registry)
        val target = Request.Builder().url(endpoint.toString()).build()
        val connect = Request.Builder().url(endpoint.resolve("/").toString()).build()
        val challenge = Response.Builder().request(connect).message("Proxy Authentication Required")
            .protocol(Protocol.HTTP_1_1).code(407).build()
        val route = mockk<Route>()
        every { route.proxy } returns Proxy(Proxy.Type.HTTP, InetSocketAddress(LoopbackProxy.HOST, 7891))
        AppProxy.withRequestUrl(target.url) {
            val answer = AppProxy.okHttpAuthenticator.authenticate(route, challenge)
            assertTrue(answer?.header("Proxy-Authorization") == Credentials.basic("fixture", "synthetic"))
            every { route.proxy } returns Proxy(Proxy.Type.HTTP, InetSocketAddress(LoopbackProxy.HOST, 7892))
            assertNull(AppProxy.okHttpAuthenticator.authenticate(route, challenge))
        }
        every { route.proxy } returns Proxy(Proxy.Type.HTTP, InetSocketAddress(LoopbackProxy.HOST, 7891))
        assertNull(AppProxy.okHttpAuthenticator.authenticate(route, challenge))
    }

    @Test
    fun temporaryAuthenticationIsBoundToExactHttpRouteAndStopsWithTheSession() {
        val request = Request.Builder().url(endpoint.toString()).build()
        val challenge = Response.Builder().request(request).message("Proxy Authentication Required")
            .protocol(Protocol.HTTP_1_1).code(407).build()
        val route = mockk<Route>()
        every { route.proxy } returns proxy.http
        val authenticator = AppProxy.okHttpAuthenticator
        val authenticated = requireNotNull(authenticator.authenticate(route, challenge))
        assertTrue(authenticated.header("Proxy-Authorization") == Credentials.basic(proxy.username, proxy.password))
        assertNull(authenticator.authenticate(route, challenge.newBuilder().request(authenticated).build()))
        assertNull(authenticator.authenticate(route, challenge.newBuilder().code(401).build()))
        assertNull(authenticator.authenticate(null, challenge))
        every { route.proxy } returns Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxy.socksPort))
        assertNull(authenticator.authenticate(route, challenge))
        every { route.proxy } returns proxy.http
        AppProxy.embedded = null
        assertNull(authenticator.authenticate(route, challenge))
    }
}
