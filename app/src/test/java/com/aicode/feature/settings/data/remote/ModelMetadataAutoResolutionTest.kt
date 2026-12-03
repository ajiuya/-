package com.aicode.feature.settings.data.remote

import android.app.Application
import android.content.ContextWrapper
import com.aicode.core.net.RepoDataFetcher
import com.aicode.feature.settings.data.local.CustomModelMetadataStore
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ModelMetadataAutoResolutionTest {
    @get:Rule val files = TemporaryFolder()
    private val context get() = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getCacheDir(): File = files.root
    }
    private val fetcher = mockk<RepoDataFetcher> {
        every { readLocalCache(any()) } returns null
        coEvery { fetch(any(), any()) } throws AssertionError("Auto resolution must remain offline")
    }

    private fun service(store: CustomModelMetadataStore): ModelMetadataService = ModelMetadataService(context, store).also {
        ModelMetadataService::class.java.getDeclaredField("repoFetcher").apply { isAccessible = true }.set(it, fetcher)
    }

    @Test
    fun builtinCatalogAutoIgnoresActualCustomOverridesAndNeverFetches() = runBlocking {
        val store = CustomModelMetadataStore(context)
        store.replace("fixture-provider", null, "gpt-4o", ModelMetadata(
            id = "gpt-4o", contextTokens = 17, supportsTools = false, inputCostUsdPerM = 999.0
        ))
        val service = service(store)
        val auto = service.resolveAuto(ProviderType.OPENAI, "gpt-4o")
        assertEquals(128_000, auto.contextTokens)
        assertEquals(16_384, auto.outputTokens)
        assertEquals(2.5, auto.inputCostUsdPerM!!, 0.0)
        assertTrue(auto.supportsTools)
        assertEquals(ModelMetadata.Source.MODELS_DEV, auto.source)
        val merged = service.resolve("fixture-provider", ProviderType.OPENAI, "gpt-4o")
        assertEquals(17, merged.contextTokens)
        assertEquals(999.0, merged.inputCostUsdPerM!!, 0.0)
        assertFalse(merged.supportsTools)
        coVerify(exactly = 0) { fetcher.fetch(any(), any()) }
    }

    @Test
    fun syntheticLocalCatalogUsesExistingProviderAndAliasRulesWithoutReadingCustomStore() = runBlocking {
        every { fetcher.readLocalCache(ModelMetadataService.MODELS_REPO_PATH) } returns """
            {"openai":{"models":{"sample":{"id":"sample","limit":{"context":7000},"tool_call":true,"cost":{"input":1.5}}}},
             "anthropic":{"models":{"sample":{"id":"sample","limit":{"context":9000},"reasoning":true}}}}
        """.trimIndent()
        val forbidden = mockk<CustomModelMetadataStore> {
            coEvery { get(any(), any()) } throws AssertionError("Auto must not read custom metadata")
            coEvery { all() } throws AssertionError("Auto must not read custom metadata")
        }
        val service = service(forbidden)
        assertEquals(7000, service.resolveAuto(ProviderType.OPENAI, "relay/SAMPLE-high").contextTokens)
        assertEquals(9000, service.resolveAuto(ProviderType.ANTHROPIC, "models/sample").contextTokens)
        coVerify(exactly = 0) { forbidden.get(any(), any()) }
        coVerify(exactly = 0) { forbidden.all() }
        coVerify(exactly = 0) { fetcher.fetch(any(), any()) }
    }

    @Test
    fun unknownKeepsExistingInferredDefaultsAndDoesNotInventPricesOrMeasuredCapabilities() = runBlocking {
        every { fetcher.readLocalCache(any()) } returns "{}"
        val service = service(CustomModelMetadataStore(context))
        for (type in ProviderType.entries) {
            val auto = service.resolveAuto(type, "fixture-unknown-123")
            assertEquals(service.resolve("", type, "fixture-unknown-123"), auto)
            assertEquals(ModelMetadata.Source.INFERRED, auto.source)
            assertEquals(128_000, auto.contextTokens)
            assertEquals(128_000, auto.inputTokens)
            assertEquals(64_000, auto.outputTokens)
            assertTrue(auto.supportsTools)
            assertFalse(auto.supportsVision)
            assertFalse(auto.supportsReasoning)
            assertNull(auto.inputCostUsdPerM)
            assertNull(auto.reasoningLevels)
        }
        coVerify(exactly = 0) { fetcher.fetch(any(), any()) }
    }
}
