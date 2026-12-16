package com.aicode.feature.agent.domain.provider

import com.aicode.feature.agent.domain.model.ReasoningCapability
import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.model.ReasoningWire
import com.aicode.feature.settings.domain.model.ModelMetadata
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 从服务端拒绝请求的提示里学习档位白名单。 */
class ReasoningLearningTest {

    @After
    fun tearDown() = ReasoningLearning.clear()

    @Test
    fun parse_validLevelsFormat() {
        val message = """{"error":{"message":"level \"minimal\" not supported, valid levels: low, medium, high, xhigh, max"}}"""
        assertEquals(
            listOf(
                ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH,
                ReasoningEffort.XHIGH, ReasoningEffort.MAX
            ),
            ReasoningLearning.parseSupportedLevels(message)
        )
    }

    @Test
    fun parse_supportedValuesFormat() {
        val message = "Unsupported value: 'none' is not supported with the 'gpt-6-astra' model. " +
            "Supported values are: 'low', 'medium', 'high', 'xhigh', 'max'"
        assertEquals(
            listOf(
                ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH,
                ReasoningEffort.XHIGH, ReasoningEffort.MAX
            ),
            ReasoningLearning.parseSupportedLevels(message)
        )
    }

    @Test
    fun astraCannotDisableBeforeAnyChannelError() {
        for (protocol in listOf(ReasoningProtocol.OPENAI_CHAT, ReasoningProtocol.OPENAI_RESPONSES)) {
            val plan = ReasoningResolver.plan(protocol, "openai/gpt-6.3-astra", "none")
            assertEquals(ReasoningWire.Effort("low"), plan.wire)
            assertEquals(ReasoningEffort.LOW, plan.effectiveLevel)
            assertEquals(ReasoningWire.Effort("max"), ReasoningResolver.plan(protocol, "gpt-6.3-astra", "max").wire)
        }
    }

    @Test
    fun channelEffortListOverridesGenericModelWithoutReenablingNone() {
        val message = """status_code=400, gpt-6.3-astra does not support reasoning effort "none"; use low, medium, high, xhigh or max"""
        val alias = "gpt-6.3"
        ReasoningLearning.observe("p1", alias, IllegalStateException(message), null, "channel")
        val learned = requireNotNull(ReasoningLearning.recall("p1", alias, "channel"))
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH,
            ReasoningEffort.XHIGH, ReasoningEffort.MAX), learned.levels)
        assertEquals(ReasoningWire.Effort("low"),
            ReasoningResolver.plan(ReasoningProtocol.OPENAI_RESPONSES, alias, "none", learned).wire)
        assertEquals(ReasoningWire.DisableEffortNone,
            ReasoningResolver.plan(ReasoningProtocol.OPENAI_RESPONSES, alias, "none").wire)
        assertNull(ReasoningLearning.parseSupportedLevels("does not support verbosity; use low, medium or high"))
    }

    @Test
    fun endpointWhitelistResolvesMetadataNoneAsAnEffortNotAnIndependentToggle() {
        val model = "gpt-5.4"
        val declared = requireNotNull(ModelMetadata(
            id = model, contextTokens = 1_050_000, supportsReasoning = true,
            reasoningLevels = listOf("none", "low", "medium", "high", "xhigh")
        ).toReasoningCapability())
        assertEquals(ReasoningWire.DisableEffortNone,
            ReasoningResolver.plan(ReasoningProtocol.OPENAI_RESPONSES, model, "none", declared).wire)

        val rejected = IllegalStateException("""does not support reasoning effort "none"; use low, medium or high""")
        ReasoningLearning.observe("p1", model, rejected, declared, "first")
        ReasoningLearning.observe("p1", model, IllegalStateException("valid levels: none, low"), declared, "second")
        val first = requireNotNull(ReasoningLearning.recall("p1", model, "first"))
        val second = requireNotNull(ReasoningLearning.recall("p1", model, "second"))
        assertFalse(first.canDisable)
        for (protocol in listOf(ReasoningProtocol.OPENAI_CHAT, ReasoningProtocol.OPENAI_RESPONSES)) {
            val plan = ReasoningResolver.plan(protocol, model, "none", first)
            assertEquals(ReasoningWire.Effort("low"), plan.wire)
            assertEquals("none", plan.clampedFrom("none"))
            assertEquals(ReasoningWire.Effort("high"), ReasoningResolver.plan(protocol, model, "xhigh", first).wire)
        }
        assertEquals(ReasoningWire.DisableEffortNone,
            ReasoningResolver.plan(ReasoningProtocol.OPENAI_RESPONSES, model, "none", second).wire)
        assertEquals(ReasoningWire.Effort("none"),
            ReasoningResolver.plan(ReasoningProtocol.OPENAI_CHAT, model, "none", second).wire)
    }

    @Test
    fun endpointWhitelistKeepsVendorToggleEvenIfMetadataOnlyListsEfforts() {
        val model = "qwen3.8-max"
        val declared = ModelMetadata(id = model, contextTokens = 0, reasoningLevels = listOf("low", "medium"))
            .toReasoningCapability()
        ReasoningLearning.observe("p1", model, IllegalStateException("valid levels: low"), declared, "channel")
        val learned = requireNotNull(ReasoningLearning.recall("p1", model, "channel"))
        assertEquals("enable_thinking=false",
            ReasoningResolver.plan(ReasoningProtocol.OPENAI_CHAT, model, "none", learned).wireSummary())
    }

    @Test
    fun parse_geminiStyleFormat() {
        assertEquals(
            listOf(ReasoningEffort.MINIMAL, ReasoningEffort.HIGH),
            ReasoningLearning.parseSupportedLevels("""level "low" not supported, valid levels: minimal, high""")
        )
    }

    @Test
    fun parse_unorderedRepeatedWhitelist_sortsKnownValuesAndKeepsNoneOnce() {
        val expected = listOf(
            ReasoningEffort.NONE, ReasoningEffort.MINIMAL, ReasoningEffort.LOW, ReasoningEffort.MEDIUM,
            ReasoningEffort.HIGH, ReasoningEffort.XHIGH, ReasoningEffort.MAX
        )
        for (message in listOf(
            "valid levels: max, none, high, low, high, custom, medium, minimal, none, xhigh",
            "Supported values are: 'max', 'none', 'high', 'low', 'high', 'custom', 'medium', 'minimal', 'none', 'xhigh'"
        )) {
            assertEquals(expected, ReasoningLearning.parseSupportedLevels(message))
        }
    }

    @Test
    fun parse_unrelatedMessage_returnsNull() {
        assertNull(ReasoningLearning.parseSupportedLevels("401 invalid api key"))
        assertNull(ReasoningLearning.parseSupportedLevels(""))
        assertNull(ReasoningLearning.parseSupportedLevels(null))
    }

    @Test
    fun observe_narrowsLevelsAndKeepsDisableInfo() {
        val current = ReasoningCapability(
            levels = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX),
            canDisable = true,
            disableKind = ReasoningCapability.DisableKind.TOGGLE_FIELD,
            source = ReasoningCapability.Source.VENDOR_TABLE
        )
        ReasoningLearning.observe(
            "p1",
            "deepseek-v4-pro",
            IllegalStateException("""level "max" not supported, valid levels: low, high"""),
            current
        )

        val learned = ReasoningLearning.recall("p1", "deepseek-v4-pro")!!
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH), learned.levels)
        // 错误文案里读不到「能否关闭」，沿用已知能力。
        assertTrue(learned.canDisable)
        assertEquals(ReasoningCapability.Source.LEARNED, learned.source)
    }

    @Test
    fun observe_unorderedWhitelist_preservesIndependentDisableBudgetAndDefault() {
        for (disableKind in listOf(
            ReasoningCapability.DisableKind.TOGGLE_FIELD,
            ReasoningCapability.DisableKind.BUDGET_ZERO,
            ReasoningCapability.DisableKind.BETWEEN_TOOLS
        )) {
            val current = ReasoningCapability(
                levels = listOf(ReasoningEffort.MAX, ReasoningEffort.MEDIUM, ReasoningEffort.LOW),
                canDisable = true, disableKind = disableKind, effortWhileDisabled = ReasoningEffort.LOW,
                budgetMin = 128, budgetMax = 8192, defaultLevel = ReasoningEffort.MEDIUM,
                source = ReasoningCapability.Source.MODELS_DEV
            )
            ReasoningLearning.observe("p1", "custom-model", IllegalStateException(
                "Supported values are: 'high', 'low', 'high', 'medium'"
            ), current)
            assertEquals(current.copy(
                levels = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
                source = ReasoningCapability.Source.LEARNED
            ), ReasoningLearning.recall("p1", "custom-model"))
        }
    }

    @Test
    fun observe_isScopedPerProvider() {
        ReasoningLearning.observe(
            "p1", "gpt-5.6-sol",
            IllegalStateException("valid levels: low, high"), null
        )
        assertTrue(ReasoningLearning.recall("p1", "gpt-5.6-sol") != null)
        // 换渠道（providerId 不同）不能串台：同一模型在不同中转站白名单可能不同。
        assertNull(ReasoningLearning.recall("p2", "gpt-5.6-sol"))
        assertNull(ReasoningLearning.recall("p1", "gpt-6-sol"))
    }

    @Test
    fun observe_effortNoneWithoutNoneInWhitelist_dropsDisable() {
        // EFFORT_NONE 的关闭与档位同值空间：白名单没有 none 时必须摘掉可关闭性，
        // 否则下次仍发 effort="none"，学习永远不生效、无限重复同一个 400。
        val current = ReasoningCapability(
            levels = listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH),
            canDisable = true,
            disableKind = ReasoningCapability.DisableKind.EFFORT_NONE,
            source = ReasoningCapability.Source.VENDOR_TABLE
        )
        ReasoningLearning.observe(
            "p1",
            "gpt-6-astra",
            IllegalStateException(
                "Unsupported value: 'none' is not supported with the 'gpt-6-astra' model. " +
                    "Supported values are: 'low', 'medium', 'high'"
            ),
            current
        )

        val learned = ReasoningLearning.recall("p1", "gpt-6-astra")!!
        assertFalse(learned.canDisable)
        assertEquals(ReasoningCapability.DisableKind.UNSUPPORTED, learned.disableKind)
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.MEDIUM, ReasoningEffort.HIGH), learned.levels)
    }

    @Test
    fun observe_effortNoneWithNoneInWhitelist_keepsDisable() {
        val current = ReasoningCapability(
            levels = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH),
            canDisable = true,
            disableKind = ReasoningCapability.DisableKind.EFFORT_NONE,
            source = ReasoningCapability.Source.VENDOR_TABLE
        )
        ReasoningLearning.observe(
            "p1", "gpt-5.6-sol",
            IllegalStateException("valid levels: none, low, high"), current
        )

        val learned = ReasoningLearning.recall("p1", "gpt-5.6-sol")!!
        assertTrue(learned.canDisable)
        assertEquals(ReasoningCapability.DisableKind.EFFORT_NONE, learned.disableKind)
        // none 不算档位，只保留在关闭能力里。
        assertEquals(listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH), learned.levels)
    }

    @Test
    fun observe_unparsableError_learnsNothing() {
        ReasoningLearning.observe("p1", "gpt-5.6-sol", IllegalStateException("429 rate limited"), null)
        assertNull(ReasoningLearning.recall("p1", "gpt-5.6-sol"))
    }

    @Test
    fun observe_ignoresBlankKeys() {
        ReasoningLearning.observe("", "gpt-5.6-sol", IllegalStateException("valid levels: low"), null)
        ReasoningLearning.observe("p1", "", IllegalStateException("valid levels: low"), null)
        assertNull(ReasoningLearning.recall("", "gpt-5.6-sol"))
        assertNull(ReasoningLearning.recall("p1", ""))
    }

    @Test
    fun clear_removesLearnedEntries() {
        ReasoningLearning.observe("p1", "m", IllegalStateException("valid levels: low"), null)
        assertFalse(ReasoningLearning.recall("p1", "m") == null)
        ReasoningLearning.clear(providerId = "p1")
        assertNull(ReasoningLearning.recall("p1", "m"))
    }

    @Test
    fun observe_keepsEndpointAndLegacyScopesIndependent() {
        ReasoningLearning.observe("p1", "model", IllegalStateException("valid levels: low"), null)
        ReasoningLearning.observe("p1", "model", IllegalStateException("valid levels: high"), null,
            "https://first.invalid")
        ReasoningLearning.observe("p1", "model", IllegalStateException("valid levels: max"), null,
            "https://second.invalid")

        assertEquals(listOf(ReasoningEffort.LOW), ReasoningLearning.recall("p1", "model")!!.levels)
        assertEquals(listOf(ReasoningEffort.HIGH),
            ReasoningLearning.recall("p1", "model", "https://first.invalid")!!.levels)
        assertEquals(listOf(ReasoningEffort.MAX),
            ReasoningLearning.recall("p1", "model", "https://second.invalid")!!.levels)
        assertNull(ReasoningLearning.recall("p1", "model", "https://third.invalid"))
        assertNull(ReasoningLearning.recall("p2", "model", "https://first.invalid"))
        assertNull(ReasoningLearning.recall("p1", "other-model", "https://first.invalid"))
    }

    @Test
    fun observe_distinguishesPathsAndQueriesOnTheSameHost() {
        val endpoints = listOf("https://proxy.invalid/first", "https://proxy.invalid/second",
            "https://proxy.invalid/first?route=alternate")
        val levels = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH, ReasoningEffort.MAX)
        endpoints.zip(levels).forEach { (endpoint, level) ->
            ReasoningLearning.observe("p1", "model", IllegalStateException("valid levels: ${level.apiValue}"),
                null, endpoint)
        }

        endpoints.zip(levels).forEach { (endpoint, level) ->
            assertEquals(listOf(level), ReasoningLearning.recall("p1", "model", endpoint)!!.levels)
        }
        assertNull(ReasoningLearning.recall("p1", "model"))
    }

    @Test
    fun reasoningPlanUsesCurrentEndpointWithoutFallingBackToLegacyLearning() {
        val declared = ReasoningCapability(levels = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH),
            source = ReasoningCapability.Source.MANUAL)
        val provider = OpenAIAdapter(mockk()).apply {
            providerId = "p1"
            model = "custom-model"
            baseUrl = "https://first.invalid"
            reasoningCapability = declared
        }
        ReasoningLearning.observe("p1", "custom-model", IllegalStateException("valid levels: low"), declared)

        assertEquals(ReasoningWire.Effort("high"), reasoningPlanFor(provider, "high").wire)
        ReasoningLearning.observe("p1", "custom-model", IllegalStateException("valid levels: low"), declared,
            provider.baseUrl)
        assertEquals(ReasoningWire.Effort("low"), reasoningPlanFor(provider, "high").wire)

        provider.baseUrl = "https://second.invalid"
        assertEquals(ReasoningWire.Effort("high"), reasoningPlanFor(provider, "high").wire)
        ReasoningLearning.clear("p1", "custom-model")
        provider.baseUrl = "https://first.invalid"
        assertEquals(ReasoningWire.Effort("high"), reasoningPlanFor(provider, "high").wire)
    }

    @Test
    fun clearModelRemovesEveryEndpointAndLegacyEntryWithoutTouchingOtherModelsOrProviders() {
        val endpoints = listOf(null, "https://first.invalid", "https://second.invalid")
        for (endpoint in endpoints) {
            ReasoningLearning.observe("p1", "model", IllegalStateException("valid levels: low"), null, endpoint)
            ReasoningLearning.observe("p1", "other", IllegalStateException("valid levels: high"), null, endpoint)
            ReasoningLearning.observe("p2", "model", IllegalStateException("valid levels: max"), null, endpoint)
        }

        ReasoningLearning.clear("p1", "model")

        for (endpoint in endpoints) {
            assertNull(ReasoningLearning.recall("p1", "model", endpoint))
            assertEquals(listOf(ReasoningEffort.HIGH), ReasoningLearning.recall("p1", "other", endpoint)!!.levels)
            assertEquals(listOf(ReasoningEffort.MAX), ReasoningLearning.recall("p2", "model", endpoint)!!.levels)
        }
    }

    @Test
    fun clearProviderRemovesAllItsModelsAndEndpointsWithoutMatchingProviderPrefixes() {
        val endpoints = listOf(null, "https://first.invalid", "https://second.invalid")
        for (endpoint in endpoints) {
            for (model in listOf("model", "other")) {
                ReasoningLearning.observe("p1", model, IllegalStateException("valid levels: low"), null, endpoint)
            }
            ReasoningLearning.observe("p1:child", "model", IllegalStateException("valid levels: high"), null, endpoint)
        }

        ReasoningLearning.clear("p1")

        for (endpoint in endpoints) {
            assertNull(ReasoningLearning.recall("p1", "model", endpoint))
            assertNull(ReasoningLearning.recall("p1", "other", endpoint))
            assertEquals(listOf(ReasoningEffort.HIGH),
                ReasoningLearning.recall("p1:child", "model", endpoint)!!.levels)
        }
    }

    @Test
    fun clearAllRemovesEveryEndpointIncludingLegacyScope() {
        val endpoints = listOf(null, "https://first.invalid", "https://second.invalid")
        for (provider in listOf("p1", "p2")) {
            for (endpoint in endpoints) {
                ReasoningLearning.observe(provider, "model", IllegalStateException("valid levels: low"), null, endpoint)
            }
        }

        ReasoningLearning.clear()

        for (provider in listOf("p1", "p2")) {
            for (endpoint in endpoints) assertNull(ReasoningLearning.recall(provider, "model", endpoint))
        }
    }

    @Test
    fun unparseableEndpointFailurePreservesExistingLearningAndOtherScopes() {
        ReasoningLearning.observe("p1", "model", IllegalStateException("valid levels: low"), null,
            "https://first.invalid")
        ReasoningLearning.observe("p1", "model", IllegalStateException("valid levels: high"), null)
        ReasoningLearning.observe("p1", "model", IllegalStateException("HTTP 429 rate limited"), null,
            "https://first.invalid")
        ReasoningLearning.observe("p1", "model", null, null, "https://second.invalid")

        assertEquals(listOf(ReasoningEffort.LOW),
            ReasoningLearning.recall("p1", "model", "https://first.invalid")!!.levels)
        assertEquals(listOf(ReasoningEffort.HIGH), ReasoningLearning.recall("p1", "model")!!.levels)
        assertNull(ReasoningLearning.recall("p1", "model", "https://second.invalid"))
    }

    @Test
    fun endpointLearningKeepsIndependentDisableBudgetsAndDefaultMetadata() {
        val current = ReasoningCapability(levels = listOf(ReasoningEffort.LOW, ReasoningEffort.HIGH),
            canDisable = true, disableKind = ReasoningCapability.DisableKind.BUDGET_ZERO,
            budgetMin = 128, budgetMax = 8192, defaultLevel = ReasoningEffort.HIGH,
            source = ReasoningCapability.Source.MANUAL)

        ReasoningLearning.observe("p1", "model", IllegalStateException("valid levels: high, low"), current,
            "https://first.invalid")

        assertEquals(current.copy(source = ReasoningCapability.Source.LEARNED),
            ReasoningLearning.recall("p1", "model", "https://first.invalid"))
        assertNull(ReasoningLearning.recall("p1", "model"))
    }
}
