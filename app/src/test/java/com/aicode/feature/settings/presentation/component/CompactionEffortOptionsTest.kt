package com.aicode.feature.settings.presentation.component

import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.model.modelMetadataKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompactionEffortOptionsTest {
    private val provider = AIProviderConfig(
        id = "dedicated", name = "Fixture", type = ProviderType.OPENAI,
        apiKey = "fixture", baseUrl = "", defaultModel = "custom"
    )

    @Test
    fun followingChatOrUsingAnUnknownModelKeepsTheGenericPreference() {
        for ((config, model) in listOf(null to "", provider to "custom", provider.copy(isEnabled = false) to "o3")) {
            val options = compactionEffortOptions(config, model, emptyMap(), ReasoningEffort.MAX)
            assertEquals(ReasoningEffort.entries, options.levels)
            assertEquals(ReasoningEffort.MAX, options.selected)
        }
    }

    @Test
    fun dedicatedModelUsesItsOwnLevelsAndAdaptsTheDisplayedSelection() {
        val metadata = ModelMetadata(id = "custom", contextTokens = 4096, reasoningLevels = listOf("high", "medium"))
        val models = mapOf(
            modelMetadataKey("other", "custom") to metadata.copy(reasoningLevels = listOf("low")),
            modelMetadataKey(provider.id, "custom") to metadata
        )
        val options = compactionEffortOptions(provider, "custom", models, ReasoningEffort.LOW)
        assertEquals(listOf(ReasoningEffort.MEDIUM, ReasoningEffort.HIGH), options.levels)
        assertEquals(ReasoningEffort.MEDIUM, options.selected)
        assertEquals(ReasoningEffort.LOW, compactionEffortOptions(null, "", models, ReasoningEffort.LOW).selected)
    }

    @Test
    fun toggleOnlyAndExplicitlyNonReasoningModelsDoNotOfferUnsupportedLevels() {
        val toggle = compactionEffortOptions(provider, "kimi-k2.5", emptyMap(), ReasoningEffort.LOW)
        assertEquals(listOf(ReasoningEffort.NONE), toggle.levels)
        assertNull(toggle.selected)
        val disabled = compactionEffortOptions(provider, "kimi-k2.5", emptyMap(), ReasoningEffort.NONE)
        assertEquals(ReasoningEffort.NONE, disabled.selected)

        val metadata = ModelMetadata(id = "custom", contextTokens = 4096, source = ModelMetadata.Source.MODELS_DEV)
        val models = mapOf(modelMetadataKey(provider.id, "custom") to metadata)
        assertTrue(compactionEffortOptions(provider, "custom", models, ReasoningEffort.HIGH).levels.isEmpty())
    }
}
