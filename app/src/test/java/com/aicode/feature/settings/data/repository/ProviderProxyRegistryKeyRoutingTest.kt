package com.aicode.feature.settings.data.repository

import com.aicode.core.util.FileLogger
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.model.ProxyType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProviderProxyRegistryKeyRoutingTest {
    private val registries = mutableListOf<ProviderProxyRegistry>()
    private val config = AIProviderConfig(
        id = "proxy-fixture", name = "Synthetic proxy", type = ProviderType.OPENAI,
        apiKey = "fake-single", baseUrl = "https://default.example.test/root/", defaultModel = "fake-model",
        multiKeyEnabled = true,
        apiKeys = listOf(ProviderKey("fake-key", baseUrl = "https://override.example.test/team/")),
        proxyEnabled = true, proxyHost = "proxy.example.test", proxyPort = 8080,
        proxyUsername = "fake-user", proxyPassword = "fake-password"
    )

    @Before
    fun prepare() {
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } returns Unit
    }

    @After
    fun release() {
        try {
            registries.forEach { registry ->
                val field = ProviderProxyRegistry::class.java.getDeclaredField("scope").apply { isAccessible = true }
                (field.get(registry) as CoroutineScope).cancel()
            }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test
    fun indexesDefaultAndEffectiveOverrideHostsAndNormalizedPaths() {
        val registry = registry(config)
        assertEquals(config.id, registry.findByUrl("DEFAULT.EXAMPLE.TEST", "/root/v1/models")?.providerId)
        val override = registry.findByUrl("OVERRIDE.EXAMPLE.TEST", "/team/v1/chat/completions")
        assertEquals(config.id, override?.providerId)
        assertEquals("/team", override?.basePath)
        assertEquals(config.proxyHost, override?.host)
        assertEquals(config.proxyPort, override?.port)
        assertEquals(config.proxyUsername, override?.username)
        assertEquals(config.proxyPassword, override?.password)
        assertNull(registry.findByUrl("override.example.test", "/teammate/v1/models"))
        assertNull(registry.findByUrl("override.example.test", "/other"))
    }

    @Test
    fun duplicateHostAndPathWithinOneProviderIsIndexedOnceWithoutConflict() {
        val registry = registry(config.copy(
            baseUrl = "https://same.example.test/api/",
            apiKeys = listOf(
                ProviderKey("fake-a", baseUrl = "https://same.example.test/api"),
                ProviderKey("fake-b", baseUrl = "https://SAME.example.test/api/?flavor=b"),
                ProviderKey("fake-c", baseUrl = "")
            )
        ))
        assertEquals(config.id, registry.findByUrl("same.example.test", "/api/models")?.providerId)
        verify(exactly = 1) { FileLogger.d(any(), "提供商代理表已刷新: 1 个主机 1 项") }
        verify(exactly = 0) { FileLogger.w(any(), any(), any()) }
    }

    @Test
    fun longestMatchingPathWinsAcrossDefaultAndOverrideEntries() {
        val broad = config.copy(id = "broad", baseUrl = "https://shared.example.test/", multiKeyEnabled = false)
        val specific = config.copy(id = "specific", apiKeys = listOf(
            ProviderKey("fake-specific", baseUrl = "https://shared.example.test/team/api")
        ))
        val registry = registry(broad, specific)
        assertEquals("specific", registry.findByUrl("shared.example.test", "/team/api/models")?.providerId)
        assertEquals("specific", registry.findByUrl("shared.example.test", "/team/api")?.providerId)
        assertEquals("broad", registry.findByUrl("shared.example.test", "/team/apix")?.providerId)
        assertEquals("broad", registry.findByUrl("shared.example.test", null)?.providerId)
        verify(exactly = 0) { FileLogger.w(any(), any(), any()) }
    }

    @Test
    fun identicalHostPathConflictRetainsTheFirstConfiguredProvider() {
        val first = config.copy(id = "first", baseUrl = "https://shared.example.test/api", multiKeyEnabled = false)
        val second = config.copy(id = "second", baseUrl = "https://unrelated.example.test/", apiKeys = listOf(
            ProviderKey("fake-second", baseUrl = "https://shared.example.test/api/")
        ), proxyHost = "second-proxy.example.test")
        assertEquals("first", registry(first, second).findByUrl("shared.example.test", "/api/models")?.providerId)
        verify(exactly = 1) { FileLogger.w(any(), match { it.contains("代理配置冲突") }, any()) }
    }

    @Test
    fun disabledMultiKeyDoesNotClaimOverrideHosts() {
        val registry = registry(config.copy(multiKeyEnabled = false))
        assertNull(registry.findByUrl("override.example.test", "/team/models"))
        assertEquals(config.id, registry.findByUrl("default.example.test", "/root/models")?.providerId)
    }

    @Test
    fun emptyOverrideUsesDefaultWhileInvalidOverridesAndBlankKeysDoNotClaimHosts() {
        val registry = registry(config.copy(apiKeys = listOf(
            ProviderKey("fake-empty", baseUrl = "  "),
            ProviderKey("fake-invalid", baseUrl = "ftp://invalid.example.test/api"),
            ProviderKey("fake-spaced", baseUrl = "https://bad.example.test/with space"),
            ProviderKey("", baseUrl = "https://blank-key.example.test/api")
        )))
        assertEquals(config.id, registry.findByUrl("default.example.test", "/root/models")?.providerId)
        assertNull(registry.findByUrl("invalid.example.test", "/api/models"))
        assertNull(registry.findByUrl("bad.example.test", "/with space/models"))
        assertNull(registry.findByUrl("blank-key.example.test", "/api/models"))
        verify(exactly = 1) { FileLogger.d(any(), "提供商代理表已刷新: 1 个主机 1 项") }
    }

    @Test
    fun disabledOrInvalidProxyLeavesTargetsUnclaimedForGlobalFallback() {
        val registry = registry(
            config.copy(id = "disabled", proxyEnabled = false),
            config.copy(id = "missing-host", proxyHost = ""),
            config.copy(id = "bad-port", proxyPort = 65536)
        )
        assertNull(registry.findByUrl("default.example.test", "/root/models"))
        assertNull(registry.findByUrl("override.example.test", "/team/models"))
        assertNull(registry.findByProxyHost(config.proxyHost, config.proxyPort))
    }

    @Test
    fun socksAuthenticationStillMatchesProxyHostAndKeepsFirstCredentials() {
        val first = config.copy(id = "first", proxyType = ProxyType.SOCKS5)
        val second = config.copy(id = "second", baseUrl = "https://second.example.test/", multiKeyEnabled = false,
            proxyUsername = "fake-second-user", proxyPassword = "fake-second-password")
        val registry = registry(first, second)
        val entry = registry.findByProxyHost("PROXY.EXAMPLE.TEST", first.proxyPort)
        assertNull(registry.findByProxyHost(first.proxyHost, first.proxyPort + 1))
        assertNull(registry(second).findByProxyHost(second.proxyHost, second.proxyPort))
        assertEquals("first", entry?.providerId)
        assertEquals(ProxyType.SOCKS5, entry?.type)
        assertEquals("fake-user", entry?.username)
        assertEquals("fake-password", entry?.password)
        assertNull(registry.findByProxyHost("unknown-proxy.example.test", first.proxyPort))
    }

    @Test
    fun invalidOverrideDoesNotStopOtherTargetsOrLaterConfigurationRefresh() {
        val updates = MutableStateFlow(listOf(config.copy(apiKeys = listOf(
            ProviderKey("fake-invalid", baseUrl = "ftp://invalid.example.test/api"),
            ProviderKey("fake-valid", baseUrl = "https://valid.example.test/team")
        ))))
        val registry = registry(updates)
        assertEquals(config.id, registry.findByUrl("default.example.test", "/root/models")?.providerId)
        assertEquals(config.id, registry.findByUrl("valid.example.test", "/team/models")?.providerId)
        assertNull(registry.findByUrl("invalid.example.test", "/api/models"))
        val refreshed = CountDownLatch(1)
        every { FileLogger.d(any(), any()) } answers { refreshed.countDown() }
        updates.value = listOf(config.copy(baseUrl = "https://later-default.example.test/root", apiKeys = listOf(
            ProviderKey("fake-later", baseUrl = "https://later.example.test/api")
        )))
        assertTrue("Synthetic proxy update did not refresh", refreshed.await(5, TimeUnit.SECONDS))
        assertEquals(config.id, registry.findByUrl("later.example.test", "/api/models")?.providerId)
        assertEquals(config.id, registry.findByUrl("later-default.example.test", "/root/models")?.providerId)
        assertNull(registry.findByUrl("valid.example.test", "/team/models"))
        assertNull(registry.findByUrl("default.example.test", "/root/models"))
    }

    private fun registry(vararg providers: AIProviderConfig): ProviderProxyRegistry = registry(flowOf(providers.toList()))

    private fun registry(updates: Flow<List<AIProviderConfig>>): ProviderProxyRegistry {
        val refreshed = CountDownLatch(1)
        every { FileLogger.d(any(), any()) } answers { refreshed.countDown() }
        val repository = mockk<AIProviderRepository> {
            every { getAllProviders() } returns updates
        }
        val registry = ProviderProxyRegistry(repository)
        registries += registry
        assertTrue("Synthetic proxy table did not refresh", refreshed.await(5, TimeUnit.SECONDS))
        return registry
    }
}
