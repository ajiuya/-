package com.aicode.core.net

import android.content.Context
import android.content.SharedPreferences
import com.aicode.feature.settings.data.repository.ProviderProxyEntry
import com.aicode.feature.settings.data.repository.ProviderProxyRegistry
import com.aicode.feature.settings.data.repository.ProxySettingsRepository
import com.aicode.feature.settings.domain.model.ProxyType
import io.mockk.every
import io.mockk.mockk
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import okhttp3.Credentials
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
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
        contextField.set(AppProxy, context)
        registryField.set(AppProxy, null)
        AppProxy.embedded = proxy
    }

    @After
    fun restore() {
        AppProxy.embedded = previousProxy
        contextField.set(AppProxy, previousContext)
        registryField.set(AppProxy, previousRegistry)
    }

    @Test
    fun temporaryProxyRespectsBypassAndProviderAndLeavesManualConfigurationUntouched() {
        assertEquals(proxy.http, AppProxy.selector.select(endpoint).single())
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
        assertEquals(proxy.http, AppProxy.selector.select(other).single())
        AppProxy.embedded = null
        assertEquals(7890, (AppProxy.selector.select(other).single().address() as InetSocketAddress).port)
        assertEquals("http://127.0.0.1:7890", AppProxy.proxyEnv(context)["HTTP_PROXY"])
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
