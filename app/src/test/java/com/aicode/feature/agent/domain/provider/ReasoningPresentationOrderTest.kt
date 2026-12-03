package com.aicode.feature.agent.domain.provider

import com.aicode.feature.agent.domain.model.DisableFieldKind
import com.aicode.feature.agent.domain.model.ReasoningCapability
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.model.ReasoningPlan
import com.aicode.feature.agent.domain.model.ReasoningWire
import com.aicode.feature.settings.domain.model.ModelMetadata
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningPresentationOrderTest {
    private val ordered = listOf(
        ReasoningEffort.MINIMAL, ReasoningEffort.LOW, ReasoningEffort.MEDIUM,
        ReasoningEffort.HIGH, ReasoningEffort.XHIGH, ReasoningEffort.MAX
    )
    private val unordered = listOf(
        ReasoningEffort.MAX, ReasoningEffort.NONE, ReasoningEffort.HIGH, ReasoningEffort.MINIMAL,
        ReasoningEffort.HIGH, ReasoningEffort.XHIGH, ReasoningEffort.LOW, ReasoningEffort.NONE,
        ReasoningEffort.MEDIUM
    )
    private fun capability() = ReasoningCapability(
        levels = unordered,
        canDisable = true,
        source = ReasoningCapability.Source.MANUAL
    )

    @Test
    fun selectableLevelsSortsDeduplicatesAndKeepsNoneUnderDisableControl() {
        val capability = capability()
        assertEquals(listOf(ReasoningEffort.NONE) + ordered, capability.selectableLevels)
        assertEquals(ordered, capability.copy(canDisable = false).selectableLevels)
        assertEquals(unordered, capability.levels)
    }

    @Test
    fun knownUiLevelsExcludeNoneAndDoNotInventOptionsForAnEmptyCapability() {
        val capability = capability()
        assertEquals(ordered, capability.selectableLevelsForUi())
        assertEquals(ordered, capability.copy(canDisable = false).selectableLevelsForUi())
        assertTrue(capability.showsThinkingToggle())
        assertFalse(capability.copy(canDisable = false).showsThinkingToggle())
        val empty = capability.copy(levels = listOf(ReasoningEffort.NONE), canDisable = false)
        assertEquals(emptyList<ReasoningEffort>(), empty.selectableLevels)
        assertEquals(emptyList<ReasoningEffort>(), empty.selectableLevelsForUi())
    }

    @Test
    fun unknownUiKeepsEveryNonNoneLevelAndTheThinkingToggle() {
        val unknown = capability().copy(source = ReasoningCapability.Source.UNKNOWN, canDisable = false)
        assertEquals(ordered, unknown.selectableLevelsForUi())
        assertEquals(ordered, ReasoningCapability.UNKNOWN.selectableLevelsForUi())
        assertTrue(unknown.showsThinkingToggle())
        assertTrue(ReasoningCapability.UNKNOWN.showsThinkingToggle())
    }

    @Test
    fun metadataConversionSortsKnownLevelsAndSeparatesNoneWithoutLosingBudgetOrDefault() {
        val metadata = ModelMetadata(
            id = "custom-model", contextTokens = 0,
            reasoningLevels = listOf("max", "none", "custom", "high", "low", "high", "default", "none"),
            reasoningBudgetMin = 128, reasoningBudgetMax = 8192, reasoningDefaultLevel = "low"
        )
        val capability = requireNotNull(metadata.toReasoningCapability())
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX), capability.levels)
        assertEquals(listOf(ReasoningEffort.NONE, ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
            capability.selectableLevels)
        assertTrue(capability.canDisable)
        assertEquals(ReasoningCapability.DisableKind.TOGGLE_FIELD, capability.disableKind)
        assertEquals(128, capability.budgetMin)
        assertEquals(8192, capability.budgetMax)
        assertEquals(ReasoningEffort.LOW, capability.defaultLevel)
        assertEquals(ReasoningCapability.Source.MODELS_DEV, capability.source)
        assertNull(metadata.copy(reasoningLevels = listOf("custom", "default"), reasoningBudgetMin = null)
            .toReasoningCapability())
    }

    @Test
    fun preferredOnLevelKeepsDeclaredDefaultThenMediumThenHighestForEveryInputOrder() {
        for (levels in listOf(unordered, unordered.reversed(), unordered.drop(3) + unordered.take(3))) {
            val capability = capability().copy(levels = levels, defaultLevel = ReasoningEffort.LOW)
            assertEquals(ReasoningEffort.LOW, capability.preferredOnLevel())
            assertEquals(ReasoningEffort.MEDIUM, capability.copy(defaultLevel = null).preferredOnLevel())
            val withoutMedium = capability.copy(levels = levels.filter { it != ReasoningEffort.MEDIUM },
                defaultLevel = ReasoningEffort.MEDIUM)
            assertEquals(ReasoningEffort.MAX, withoutMedium.preferredOnLevel())
            assertEquals(ReasoningEffort.MAX, withoutMedium.copy(defaultLevel = ReasoningEffort.NONE).preferredOnLevel())
        }
        assertNull(capability().copy(levels = listOf(ReasoningEffort.NONE), defaultLevel = ReasoningEffort.NONE)
            .preferredOnLevel())
        assertNull(ReasoningCapability.UNKNOWN.preferredOnLevel())
    }

    @Test
    fun normalizingKnownLevelsPreservesExplicitEffortAndBudgetPlansAcrossProtocols() {
        data class Case(
            val protocol: ReasoningProtocol,
            val model: String,
            val requested: String,
            val expected: ReasoningPlan,
            val budgetRange: IntRange? = null
        )
        val cases = listOf(
            Case(ReasoningProtocol.OPENAI_CHAT, "gpt-5.6-sol", "max",
                ReasoningPlan(ReasoningWire.Effort("max"), ReasoningEffort.MAX)),
            Case(ReasoningProtocol.OPENAI_RESPONSES, "gpt-5.5", "max",
                ReasoningPlan(ReasoningWire.Effort("xhigh"), ReasoningEffort.XHIGH, ReasoningPlan.Reason.CLAMPED_DOWN)),
            Case(ReasoningProtocol.ANTHROPIC, "claude-opus-4-7", "max",
                ReasoningPlan(ReasoningWire.Effort("max"), ReasoningEffort.MAX)),
            Case(ReasoningProtocol.ANTHROPIC, "claude-sonnet-4-6", "xhigh",
                ReasoningPlan(ReasoningWire.Effort("high"), ReasoningEffort.HIGH, ReasoningPlan.Reason.CLAMPED_DOWN)),
            Case(ReasoningProtocol.ANTHROPIC, "claude-sonnet-4-5", "medium",
                ReasoningPlan(ReasoningWire.Budget(4096), ReasoningEffort.MEDIUM)),
            Case(ReasoningProtocol.ANTHROPIC, "claude-sonnet-4-5", "high",
                ReasoningPlan(ReasoningWire.Budget(2048), ReasoningEffort.HIGH), 1024..2048),
            Case(ReasoningProtocol.GEMINI, "gemini-3-pro", "minimal",
                ReasoningPlan(ReasoningWire.Effort("low"), ReasoningEffort.LOW, ReasoningPlan.Reason.CLAMPED_UP)),
            Case(ReasoningProtocol.GEMINI, "gemini-2.5-flash", "high",
                ReasoningPlan(ReasoningWire.Budget(8192), ReasoningEffort.HIGH)),
            Case(ReasoningProtocol.GEMINI, "gemini-2.5-flash", "low",
                ReasoningPlan(ReasoningWire.Budget(2048), ReasoningEffort.LOW), 2048..4096)
        )
        for (case in cases) {
            val base = ReasoningResolver.capability(case.protocol, case.model)
            assertTrue("${case.protocol}:${case.model} must use a known capability", base.isKnown)
            val raw = base.copy(
                levels = base.levels.reversed() + base.levels,
                budgetMin = case.budgetRange?.first ?: base.budgetMin,
                budgetMax = case.budgetRange?.last ?: base.budgetMax
            )
            val normalized = raw.copy(levels = raw.selectableLevelsForUi())
            for ((stage, capability) in listOf("unordered" to raw, "normalized" to normalized)) {
                assertEquals("${case.protocol}:${case.model}:${case.requested}:$stage", case.expected,
                    ReasoningResolver.plan(case.protocol, case.model, case.requested, capability))
            }
        }
    }

    @Test
    fun normalizingKnownLevelsPreservesDefaultAndNoneBoundariesAcrossProtocols() {
        data class Case(val protocol: ReasoningProtocol, val model: String, val none: ReasoningPlan)
        val cases = listOf(
            Case(ReasoningProtocol.OPENAI_CHAT, "gpt-5.6-sol",
                ReasoningPlan(ReasoningWire.Effort("none"), reason = ReasoningPlan.Reason.ENDPOINT_MAY_IGNORE)),
            Case(ReasoningProtocol.OPENAI_RESPONSES, "gpt-5.6-sol",
                ReasoningPlan(ReasoningWire.DisableEffortNone)),
            Case(ReasoningProtocol.OPENAI_RESPONSES, "gpt-6-astra",
                ReasoningPlan(ReasoningWire.Effort("low"), ReasoningEffort.LOW, ReasoningPlan.Reason.CANNOT_DISABLE)),
            Case(ReasoningProtocol.ANTHROPIC, "claude-opus-5",
                ReasoningPlan(ReasoningWire.DisableToggle(DisableFieldKind.THINKING_TYPE), extraEffort = "high")),
            Case(ReasoningProtocol.ANTHROPIC, "claude-sonnet-5.5",
                ReasoningPlan(ReasoningWire.BetweenTools)),
            Case(ReasoningProtocol.ANTHROPIC, "claude-opus-5.5",
                ReasoningPlan(ReasoningWire.Effort("low"), ReasoningEffort.LOW, ReasoningPlan.Reason.CANNOT_DISABLE)),
            Case(ReasoningProtocol.GEMINI, "gemini-2.5-flash",
                ReasoningPlan(ReasoningWire.Budget(0))),
            Case(ReasoningProtocol.GEMINI, "gemini-2.5-pro",
                ReasoningPlan(ReasoningWire.Budget(1024), ReasoningEffort.LOW, ReasoningPlan.Reason.CANNOT_DISABLE)),
            Case(ReasoningProtocol.GEMINI, "gemini-3-pro",
                ReasoningPlan(ReasoningWire.Effort("low"), ReasoningEffort.LOW, ReasoningPlan.Reason.CANNOT_DISABLE))
        )
        for (case in cases) {
            val base = ReasoningResolver.capability(case.protocol, case.model)
            assertTrue("${case.protocol}:${case.model} must use a known capability", base.isKnown)
            val raw = base.copy(levels = base.levels.reversed() + base.levels)
            val normalized = raw.copy(levels = raw.selectableLevelsForUi())
            for ((stage, capability) in listOf("unordered" to raw, "normalized" to normalized)) {
                val label = "${case.protocol}:${case.model}:$stage"
                assertEquals("$label:none", case.none,
                    ReasoningResolver.plan(case.protocol, case.model, "none", capability))
                for (requested in listOf(null, "default")) {
                    assertEquals("$label:$requested",
                        ReasoningPlan(ReasoningWire.Omit, reason = ReasoningPlan.Reason.FOLLOW_DEFAULT),
                        ReasoningResolver.plan(case.protocol, case.model, requested, capability))
                }
            }
        }
    }

    @Test
    fun presentationAndMetadataOrderAreIndependentOfLanguage() {
        val original = Locale.getDefault()
        try {
            for (locale in listOf(Locale.US, Locale.SIMPLIFIED_CHINESE, Locale.forLanguageTag("tr-TR"))) {
                Locale.setDefault(locale)
                val capability = capability()
                assertEquals(locale.toLanguageTag(), ordered, capability.selectableLevelsForUi())
                assertEquals(locale.toLanguageTag(), listOf(ReasoningEffort.NONE) + ordered, capability.selectableLevels)
                val metadata = ModelMetadata(id = "custom-model", contextTokens = 0,
                    reasoningLevels = unordered.map { it.apiValue })
                assertEquals(locale.toLanguageTag(), ordered, metadata.toReasoningCapability()?.levels)
            }
        } finally {
            Locale.setDefault(original)
        }
    }
}
