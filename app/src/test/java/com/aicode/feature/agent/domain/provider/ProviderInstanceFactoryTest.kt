package com.aicode.feature.agent.domain.provider

import com.aicode.feature.agent.domain.model.SpeedTier
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.KeyRotationStrategy
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProviderInstanceFactoryTest {
    private val metadata = mockk<ModelMetadataService>()
    private val settings = mockk<GeneralSettingsRepository>()
    private val keys = ProviderKeyRotator()
    private val limiter = ProviderRequestConcurrencyLimiter()
    private val factory = ProviderInstanceFactory(mockk(), mockk(), mockk(), metadata, settings, keys, limiter,
        webSocketClient = mockk<okhttp3.OkHttpClient>(relaxed = true),
        httpHooks = javax.inject.Provider { mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true) })
    private val config = AIProviderConfig(id = "p", name = "Provider", type = ProviderType.OPENAI, apiKey = "one",
        baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model"),
        customHeaders = mapOf("X-Custom" to "value"), openaiChatCacheKey = false)

    private fun configure() {
        coEvery { metadata.resolve("p", any(), "model") } returns ModelMetadata("model", contextTokens = 64_000,
            outputTokens = 8192, supportsCustomTemperature = true, supportsReasoning = true, reasoningLevels = listOf("low", "high"))
        coEvery { settings.firstByteTimeoutMs() } returns 12_345
        coEvery { settings.streamIdleTimeoutMs() } returns 23_456
        coEvery { settings.maxNetworkRetries() } returns 4
        coEvery { settings.speedTier() } returns SpeedTier.STANDARD
    }

    @Test fun standaloneProviderRetainsHeadersMetadataTimeoutsAndDynamicSpeedSource() = runBlocking<Unit> {
        configure()
        val provider = factory.create(config, "session") as OpenAIAdapter
        assertEquals("one", provider.apiKey)
        assertEquals(config.customHeaders, provider.customHeaders)
        assertEquals(config.id, provider.providerId)
        assertEquals("session", provider.logSessionId)
        assertEquals(8192, provider.maxOutputTokens)
        assertEquals(12_345L, provider.firstByteTimeoutMs)
        assertEquals(23_456L, provider.streamIdleTimeoutMs)
        assertEquals(4, provider.maxNetworkRetries)
        assertNotNull(provider.reasoningCapability)
        assertFalse(provider.chatCacheKeyEnabled)
        assertNotNull(provider.speedTierSource)
        assertEquals(SpeedTier.STANDARD, provider.speedTierSource.invoke())
        assertNotSame(provider, factory.create(config, "session"))
    }

    @Test fun everyAdapterReceivesSharedLimiterProviderIdAndConfiguredCapacity() = runBlocking<Unit> {
        configure()
        for (type in ProviderType.entries) {
            val limited = config.copy(type = type, maxConcurrentRequests = 3)
            val first = factory.create(limited, "first")
            val second = factory.create(limited.copy(maxConcurrentRequests = 0), "second")
            assertNotSame(first, second)
            assertSame(limiter, first.requestConcurrencyLimiter)
            assertSame(limiter, second.requestConcurrencyLimiter)
            assertEquals(config.id, first.providerId)
            assertEquals(3, first.maxConcurrentRequests)
            assertEquals(0, second.maxConcurrentRequests)
        }
    }

    @Test fun multikeyFailoverIsSharedStickyAndKeepsCoolingSemantics() = runBlocking<Unit> {
        configure()
        val multi = config.copy(multiKeyEnabled = true, apiKeys = listOf(ProviderKey("one"), ProviderKey("two")))
        val first = factory.create(multi, "session")
        val switched = first.keySwitcher!!.invoke(StreamApiException("insufficient_quota", "quota"), multi.apiKeys[0].id, setOf(multi.apiKeys[0].id))
        assertEquals("two", switched?.newKey)
        assertEquals("two", factory.create(multi, "session").apiKey)
        try {
            first.keySwitcher!!.invoke(StreamApiException("insufficient_quota", "quota"), multi.apiKeys[1].id, multi.apiKeys.map { it.id }.toSet())
            fail("Expected all keys failed")
        } catch (_: AllKeysFailedException) { }
    }

    @Test fun singleKeyNeverInstallsAnUnusableFailoverAndProviderTypesStayIndependent() = runBlocking<Unit> {
        configure()
        assertNull(factory.create(config, null).keySwitcher)
        val anthropic = factory.create(config.copy(type = ProviderType.ANTHROPIC, anthropicCacheBreakpoints = false), "a")
        val gemini = factory.create(config.copy(type = ProviderType.GEMINI), "g")
        assertTrue(anthropic is AnthropicAdapter)
        assertFalse((anthropic as AnthropicAdapter).cacheBreakpointsEnabled)
        assertTrue(gemini is GeminiAdapter)
        assertEquals(8192, gemini.maxOutputTokens)
    }

    @Test fun overriddenKeyFallsBackToProviderAddressOnAllAdapterTypes() = runBlocking<Unit> {
        configure()
        for (type in ProviderType.entries) {
            val multi = config.copy(type = type, multiKeyEnabled = true, keyCooldownMinutes = 0,
                apiKeys = listOf(ProviderKey("one", baseUrl = "https://first.invalid"), ProviderKey("two")))
            val sessionId = "session-$type"
            val provider = factory.create(multi, sessionId)
            val tried = mutableSetOf(provider.keyEntry!!.id)
            assertEquals("one", provider.apiKey)
            assertEquals("https://first.invalid", provider.baseUrl)

            val switched = provider.switchKeyOnFailure(StreamApiException("insufficient_quota", "quota"), tried)!!

            assertEquals(KeySwitchOutcome("two", 2, 2, config.baseUrl, newEntry = multi.apiKeys[1]), switched)
            assertEquals("two", provider.apiKey)
            assertEquals(config.baseUrl, provider.baseUrl)
            assertEquals(multi.apiKeys.map { it.id }.toSet(), tried)
            val next = factory.create(multi, sessionId)
            assertNotSame(provider, next)
            assertEquals("two", next.apiKey)
            assertEquals(config.baseUrl, next.baseUrl)
        }
    }

    @Test fun weightedFirstSelectionUsesItsOwnAddressAndStaysSticky() = runBlocking<Unit> {
        configure()
        val multi = config.copy(multiKeyEnabled = true, keyRotationStrategy = KeyRotationStrategy.ROUND_ROBIN,
            apiKeys = listOf(ProviderKey("one", 1, "https://first.invalid"),
                ProviderKey("two", 3, "https://weighted.invalid")))

        val first = factory.create(multi, "weighted-session")
        val second = factory.create(multi, "weighted-session")

        assertEquals("two", first.apiKey)
        assertEquals("https://weighted.invalid", first.baseUrl)
        assertNotSame(first, second)
        assertEquals(first.apiKey, second.apiKey)
        assertEquals(first.baseUrl, second.baseUrl)
    }

    @Test fun disabledMultiKeyModeIgnoresStoredAddressOverrides() = runBlocking<Unit> {
        configure()
        val disabled = config.copy(apiKeys = listOf(ProviderKey("one", baseUrl = "https://unused.invalid"),
            ProviderKey("two", baseUrl = "https://other.invalid")), multiKeyEnabled = false)

        val provider = factory.create(disabled, "session")

        assertEquals("one", provider.apiKey)
        assertEquals(config.baseUrl, provider.baseUrl)
        assertNull(provider.keySwitcher)
    }

    @Test fun zeroWeightCandidateCannotSupplyInitialOrSuccessorAddress() = runBlocking<Unit> {
        configure()
        val multi = config.copy(multiKeyEnabled = true, apiKeys = listOf(
            ProviderKey("disabled", 0, "https://disabled.invalid"),
            ProviderKey("one", baseUrl = "https://first.invalid"), ProviderKey("two")))
        val provider = factory.create(multi, "session")
        assertEquals("one", provider.apiKey)
        assertEquals("https://first.invalid", provider.baseUrl)

        val switched = provider.switchKeyOnFailure(StreamApiException("insufficient_quota", "quota"), mutableSetOf(provider.keyEntry!!.id))!!

        assertEquals(KeySwitchOutcome("two", 3, 3, config.baseUrl, newEntry = multi.apiKeys[2]), switched)
        assertEquals(config.baseUrl, provider.baseUrl)
    }

    @Test fun emptyAndFullyDisabledCandidatesFailBeforeMetadataResolution() = runBlocking<Unit> {
        for (unusable in listOf(
            config.copy(apiKey = "", multiKeyEnabled = true, apiKeys = listOf(ProviderKey(""))),
            config.copy(multiKeyEnabled = true, apiKeys = listOf(ProviderKey("one", 0), ProviderKey("two", 0)))
        )) {
            try {
                factory.create(unusable, "session")
                fail("Expected unavailable keys")
            } catch (error: IllegalStateException) {
                assertTrue(error.message!!.contains(config.name))
            }
        }
        coVerify(exactly = 0) { metadata.resolve(any(), any(), any()) }
    }

    @Test fun allCoolingKeysDoNotProduceAProviderWithFallbackCredentials() = runBlocking<Unit> {
        val coolingKeys = mockk<ProviderKeyRotator>()
        every { coolingKeys.activeEntry(any(), any()) } returns null
        val coolingFactory = ProviderInstanceFactory(mockk(), mockk(), mockk(), metadata, settings, coolingKeys, limiter,
            webSocketClient = mockk<okhttp3.OkHttpClient>(relaxed = true),
            httpHooks = javax.inject.Provider { mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true) })
        val multi = config.copy(multiKeyEnabled = true, apiKeys = listOf(
            ProviderKey("one", baseUrl = "https://first.invalid"), ProviderKey("two")))

        try {
            coolingFactory.create(multi, "session")
            fail("Expected unavailable keys")
        } catch (error: IllegalStateException) {
            assertTrue(error.message!!.contains(config.name))
        }
        coVerify(exactly = 0) { metadata.resolve(any(), any(), any()) }
    }

    @Test fun unrelatedFailureLeavesKeyAddressAndAttemptSetUntouched() = runBlocking<Unit> {
        configure()
        val multi = config.copy(multiKeyEnabled = true, apiKeys = listOf(
            ProviderKey("one", baseUrl = "https://first.invalid"), ProviderKey("two")))
        val provider = factory.create(multi, "session")
        val tried = mutableSetOf(provider.keyEntry!!.id)

        assertNull(provider.switchKeyOnFailure(IllegalStateException("HTTP 500 upstream failure"), tried))

        assertEquals("one", provider.apiKey)
        assertEquals("https://first.invalid", provider.baseUrl)
        assertEquals(setOf(multi.apiKeys[0].id), tried)
        assertEquals("one", factory.create(multi, "session").apiKey)
        assertEquals("one", factory.create(multi, "another-session").apiKey)
    }

    @Test fun exhaustedCandidatesKeepLastUsableAddressAndDoNotRetryPriorKeys() = runBlocking<Unit> {
        configure()
        val multi = config.copy(multiKeyEnabled = true, apiKeys = listOf(
            ProviderKey("one", baseUrl = "https://first.invalid"), ProviderKey("two")))
        val provider = factory.create(multi, "session")
        val tried = mutableSetOf(provider.keyEntry!!.id)
        provider.switchKeyOnFailure(StreamApiException("insufficient_quota", "quota"), tried)
        val terminalFailure = StreamApiException("insufficient_quota", "quota")

        try {
            provider.switchKeyOnFailure(terminalFailure, tried)
            fail("Expected all keys failed")
        } catch (error: AllKeysFailedException) {
            assertSame(terminalFailure, error.cause)
        }

        assertEquals("two", provider.apiKey)
        assertEquals(config.baseUrl, provider.baseUrl)
        assertEquals(multi.apiKeys.map { it.id }.toSet(), tried)
        val nextSession = factory.create(multi, "another-session")
        assertEquals("two", nextSession.apiKey)
        assertEquals(config.baseUrl, nextSession.baseUrl)
    }

    @Test fun configuredFailureStatusCodesStillControlAddressSwitching() = runBlocking<Unit> {
        configure()
        val multi = config.copy(multiKeyEnabled = true, keySwitchStatusCodes = listOf(418), apiKeys = listOf(
            ProviderKey("one", baseUrl = "https://first.invalid"), ProviderKey("two")))
        val provider = factory.create(multi, "session")
        val tried = mutableSetOf(provider.keyEntry!!.id)

        assertNull(provider.switchKeyOnFailure(IllegalStateException("HTTP 401 rejected"), tried))
        assertEquals("https://first.invalid", provider.baseUrl)
        assertNotNull(provider.switchKeyOnFailure(IllegalStateException("HTTP 418 rejected"), tried))
        assertEquals("two", provider.apiKey)
        assertEquals(config.baseUrl, provider.baseUrl)
    }

    @Test fun legacyThreeArgumentOutcomePreservesCurrentAddress() = runBlocking<Unit> {
        configure()
        val provider = factory.create(config, "session")
        provider.keyEntry = null
        provider.baseUrl = "https://legacy.invalid"
        provider.keySwitcher = { _, currentKey, attempted ->
            assertEquals("one", currentKey)
            assertEquals(setOf("one"), attempted)
            KeySwitchOutcome("two", 2, 2)
        }
        val tried = mutableSetOf("one")

        val switched = provider.switchKeyOnFailure(IllegalStateException("failure"), tried)!!

        assertNull(switched.newBaseUrl)
        assertEquals("two", provider.apiKey)
        assertEquals("https://legacy.invalid", provider.baseUrl)
        assertEquals(setOf("one", "two"), tried)
    }

    @Test fun configurationEditsApplyToNewInstancesWithoutChangingExistingAdapters() = runBlocking<Unit> {
        configure()
        val original = config.copy(multiKeyEnabled = true, apiKeys = listOf(
            ProviderKey("one", baseUrl = "https://old.invalid"), ProviderKey("two")))
        val existing = factory.create(original, "session")
        val edited = original.copy(baseUrl = "https://new-default.invalid", apiKeys = listOf(
            ProviderKey("one", baseUrl = "https://edited.invalid"), ProviderKey("two")))

        val replacement = factory.create(edited, "session")

        assertNotSame(existing, replacement)
        assertEquals("one", replacement.apiKey)
        assertEquals("https://edited.invalid", replacement.baseUrl)
        assertEquals("https://old.invalid", existing.baseUrl)
        replacement.switchKeyOnFailure(StreamApiException("insufficient_quota", "quota"), mutableSetOf(replacement.keyEntry!!.id))
        assertEquals("https://new-default.invalid", replacement.baseUrl)
        assertEquals("one", existing.apiKey)
        assertEquals("https://old.invalid", existing.baseUrl)
        assertEquals("https://new-default.invalid", factory.create(edited, "session").baseUrl)
    }

    @Test fun providerCooldownAndAddressesAreIsolatedForTheSameSessionAndKeyValues() = runBlocking<Unit> {
        configure()
        coEvery { metadata.resolve("other", any(), "model") } returns ModelMetadata("model", contextTokens = 64_000)
        val firstConfig = config.copy(multiKeyEnabled = true, apiKeys = listOf(
            ProviderKey("one", baseUrl = "https://first.invalid"), ProviderKey("two")))
        val otherConfig = firstConfig.copy(id = "other", baseUrl = "https://other-default.invalid",
            apiKeys = listOf(ProviderKey("one", baseUrl = "https://other-first.invalid"), ProviderKey("two")))
        val first = factory.create(firstConfig, "session")
        val other = factory.create(otherConfig, "session")

        first.switchKeyOnFailure(StreamApiException("insufficient_quota", "quota"), mutableSetOf(first.keyEntry!!.id))

        assertEquals("two", first.apiKey)
        assertEquals(config.baseUrl, first.baseUrl)
        assertEquals("one", other.apiKey)
        assertEquals("https://other-first.invalid", other.baseUrl)
        val otherNext = factory.create(otherConfig, "another-session")
        assertEquals("one", otherNext.apiKey)
        assertEquals("https://other-first.invalid", otherNext.baseUrl)
    }

    @Test fun concurrentSessionsKeepIndependentAdaptersAndStickySuccessorAddresses() = runBlocking<Unit> {
        configure()
        val multi = config.copy(multiKeyEnabled = true, keyCooldownMinutes = 0, apiKeys = listOf(
            ProviderKey("one", baseUrl = "https://first.invalid"), ProviderKey("two")))
        val providers = (1..12).map { index ->
            async(Dispatchers.Default) {
                val session = "parallel-$index"
                val provider = factory.create(multi, session)
                val untouched = factory.create(multi, session)
                assertNotSame(provider, untouched)
                provider.switchKeyOnFailure(StreamApiException("insufficient_quota", "quota"), mutableSetOf(provider.keyEntry!!.id))
                assertEquals("one", untouched.apiKey)
                assertEquals("https://first.invalid", untouched.baseUrl)
                val next = factory.create(multi, session)
                assertEquals("two", next.apiKey)
                assertEquals(config.baseUrl, next.baseUrl)
                provider
            }
        }.awaitAll()

        assertEquals(12, providers.toSet().size)
        assertTrue(providers.all { it.apiKey == "two" && it.baseUrl == config.baseUrl })
    }

    @Test fun responseWebSocketRequiresOpenAIResponsesAndExplicitOptIn() = runBlocking<Unit> {
        configure()
        for (type in ProviderType.entries) {
            for (responses in listOf(false, true)) {
                for (enabled in listOf(false, true)) {
                    val provider = factory.create(config.copy(type = type, useResponseApi = responses,
                        useResponseWebSocket = enabled), "session")
                    assertEquals(type == ProviderType.OPENAI && responses && enabled,
                        (provider as? OpenAIAdapter)?.useResponseWebSocket ?: false)
                }
            }
        }
    }

    @Test fun httpHooksAreResolvedLazilyAndObserveChangesOnAnExistingAdapter() = runBlocking<Unit> {
        configure()
        val first = mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true)
        val replacement = mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true)
        var current = first
        var lookups = 0
        val dynamicFactory = ProviderInstanceFactory(mockk(), mockk(), mockk(), metadata, settings, keys, limiter,
            webSocketClient = mockk<okhttp3.OkHttpClient>(relaxed = true),
            httpHooks = javax.inject.Provider { lookups++; current })
        val provider = dynamicFactory.create(config.copy(useResponseApi = true, useResponseWebSocket = true), "session") as OpenAIAdapter
        assertEquals(0, lookups)

        every { first.hasHttpHooks() } returns false
        assertFalse(provider.httpHooksActive())
        every { first.hasHttpHooks() } returns true
        assertTrue(provider.httpHooksActive())
        current = replacement
        every { replacement.hasHttpHooks() } returns false
        assertFalse(provider.httpHooksActive())
        every { replacement.hasHttpHooks() } returns true
        assertTrue(provider.httpHooksActive())
        assertEquals(4, lookups)
    }
}
