package com.aicode.feature.settings.data.repository

import com.aicode.core.util.FileLogger
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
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

class KeyEntryProxyRoutingTest {
    private val registries = mutableListOf<ProviderProxyRegistry>()
    private val config = AIProviderConfig(
        id = "entry-proxy", name = "Synthetic entry proxy", type = ProviderType.OPENAI,
        apiKey = "fake-single", baseUrl = "https://default.example.test/root", defaultModel = "wire-model",
        multiKeyEnabled = true, apiKeys = listOf(
            ProviderKey("fake-shared", baseUrl = "http://127.0.0.1:18021/one/"),
            ProviderKey("fake-shared", baseUrl = "http://127.0.0.1:18022/two/")
        ),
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
            val field = ProviderProxyRegistry::class.java.getDeclaredField("scope").apply { isAccessible = true }
            registries.forEach { (field.get(it) as CoroutineScope).cancel() }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test
    fun sameTokenEntriesIndexBothLocalAddressesAndKeepProxyCredentials() {
        val registry = registry(flowOf(listOf(config)))
        for (path in listOf("/one", "/two")) {
            val entry = registry.findByUrl("127.0.0.1", "$path/v1/models")
            assertEquals(config.id, entry?.providerId)
            assertEquals(path, entry?.basePath)
            assertEquals(config.proxyHost, entry?.host)
            assertEquals(config.proxyPort, entry?.port)
            assertEquals(config.proxyUsername, entry?.username)
            assertEquals(config.proxyPassword, entry?.password)
        }
        assertEquals(config.id, registry.findByUrl("DEFAULT.EXAMPLE.TEST", "/root/models")?.providerId)
        assertNull(registry.findByUrl("127.0.0.1", "/twosome/models"))
        assertNull(registry.findByUrl("127.0.0.1", "/other/models"))
    }

    @Test
    fun invalidSameTokenEntryDoesNotHideLaterValidAddressOrClaimInvalidHost() {
        val registry = registry(flowOf(listOf(config.copy(apiKeys = listOf(
            ProviderKey("fake-shared", baseUrl = "ftp://invalid.example.test/one"),
            ProviderKey("fake-shared", baseUrl = "http://127.0.0.1:18022/two")
        )))))
        assertEquals(config.id, registry.findByUrl("127.0.0.1", "/two/models")?.providerId)
        assertEquals(config.id, registry.findByUrl("default.example.test", "/root/models")?.providerId)
        assertNull(registry.findByUrl("invalid.example.test", "/one/models"))
    }

    @Test
    fun overlappingSameTokenPathsUseLongestMatchAndDisabledModeIgnoresOverrides() {
        val broad = config.copy(id = "broad", multiKeyEnabled = false, baseUrl = "http://127.0.0.1/")
        val specific = config.copy(apiKeys = listOf(
            ProviderKey("fake-shared", baseUrl = "http://127.0.0.1:18021/team"),
            ProviderKey("fake-shared", baseUrl = "http://127.0.0.1:18022/team/narrow")
        ))
        val indexed = registry(flowOf(listOf(broad, specific)))
        assertEquals("/team/narrow", indexed.findByUrl("127.0.0.1", "/team/narrow/models")?.basePath)
        assertEquals("/team", indexed.findByUrl("127.0.0.1", "/team/models")?.basePath)
        assertEquals("broad", indexed.findByUrl("127.0.0.1", "/teamwork/models")?.providerId)
        val disabled = registry(flowOf(listOf(config.copy(multiKeyEnabled = false))))
        assertNull(disabled.findByUrl("127.0.0.1", "/one/models"))
        assertNull(disabled.findByUrl("127.0.0.1", "/two/models"))
        assertEquals(config.id, disabled.findByUrl("default.example.test", "/root/models")?.providerId)
    }

    @Test
    fun replacingOnlyOneSameTokenAddressRefreshesItsMappingWithoutLosingSibling() {
        val updates = MutableStateFlow(listOf(config))
        val registry = registry(updates)
        val refreshed = CountDownLatch(1)
        every { FileLogger.d(any(), any()) } answers { refreshed.countDown() }
        updates.value = listOf(config.copy(apiKeys = listOf(
            config.apiKeys[0], config.apiKeys[1].copy(baseUrl = "http://127.0.0.1:18023/three")
        )))
        assertTrue("Synthetic entry proxy update did not refresh", refreshed.await(5, TimeUnit.SECONDS))
        assertEquals(config.id, registry.findByUrl("127.0.0.1", "/one/models")?.providerId)
        assertEquals(config.id, registry.findByUrl("127.0.0.1", "/three/models")?.providerId)
        assertNull(registry.findByUrl("127.0.0.1", "/two/models"))
    }

    private fun registry(updates: Flow<List<AIProviderConfig>>): ProviderProxyRegistry {
        val refreshed = CountDownLatch(1)
        every { FileLogger.d(any(), any()) } answers { refreshed.countDown() }
        val repository = mockk<AIProviderRepository> { every { getAllProviders() } returns updates }
        val registry = ProviderProxyRegistry(repository).also { registries += it }
        assertTrue("Synthetic entry proxy table did not refresh", refreshed.await(5, TimeUnit.SECONDS))
        return registry
    }
}
