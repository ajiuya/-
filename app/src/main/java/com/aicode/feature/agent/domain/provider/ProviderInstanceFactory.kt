package com.aicode.feature.agent.domain.provider

import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.GeneralSettingsRepository
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.plugin.runtime.PluginHookDispatcher
import okhttp3.OkHttpClient
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Provider
import javax.inject.Singleton

@Singleton
class ProviderInstanceFactory @Inject constructor(
    private val openAIApi: OpenAIApi,
    private val anthropicApi: AnthropicApi,
    private val geminiApi: GeminiApi,
    private val modelMetadataService: ModelMetadataService,
    private val generalSettingsRepository: GeneralSettingsRepository,
    private val keyRotator: ProviderKeyRotator,
    private val requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter,
    @Named("OpenAIResponsesWebSocket") private val webSocketClient: OkHttpClient,
    private val httpHooks: Provider<PluginHookDispatcher>
) {
    suspend fun create(config: AIProviderConfig, sessionId: String?): AIProvider {
        val provider: AIProvider = when (config.type) {
            ProviderType.ANTHROPIC -> AnthropicAdapter(anthropicApi).also {
                it.cacheBreakpointsEnabled = config.anthropicCacheBreakpoints
            }
            ProviderType.GEMINI -> GeminiAdapter(geminiApi)
            else -> OpenAIAdapter(openAIApi, webSocketClient).also {
                it.chatCacheKeyEnabled = config.openaiChatCacheKey
                it.speedTierSource = generalSettingsRepository::speedTier
                it.useResponseWebSocket = config.type == ProviderType.OPENAI && config.useResponseApi && config.useResponseWebSocket
                it.httpHooksActive = { httpHooks.get().hasHttpHooks() }
            }
        }
        val activeKeys = config.effectiveApiKeys
        val activeEntry = keyRotator.activeEntry(config, sessionId)
            ?: throw IllegalStateException("「${config.name}」的 Key 均在冷却中，请稍后重试")
        provider.apiKey = activeEntry.value
        provider.baseUrl = config.effectiveBaseUrl(activeEntry)
        provider.keyEntry = activeEntry
        provider.keySwitcher = if (activeKeys.size > 1) {
            { error, failedEntryId, triedEntryIds ->
                if (!error.isKeySwitchFailure(config.effectiveKeySwitchStatusCodes)) {
                    null
                } else {
                    val switched = keyRotator.reportEntryFailure(config.id, sessionId, failedEntryId, triedEntryIds)
                        ?: throw AllKeysFailedException(
                            "「${config.name}」的 ${activeKeys.size} 个 Key 均失败：${error.message ?: error.javaClass.simpleName}", error
                        )
                    KeySwitchOutcome(
                        newKey = switched.newKey,
                        newIndex = switched.newIndex,
                        total = switched.total,
                        newBaseUrl = config.effectiveBaseUrl(switched.newEntry),
                        newEntry = switched.newEntry
                    )
                }
            }
        } else null
        provider.model = config.effectiveModel
        provider.useFullUrl = config.useFullUrl
        provider.useResponseApi = config.useResponseApi
        provider.providerId = config.id
        provider.requestConcurrencyLimiter = requestConcurrencyLimiter
        provider.maxConcurrentRequests = config.maxConcurrentRequests
        provider.logSessionId = sessionId
        provider.customHeaders = config.customHeaders
        val metadata = modelMetadataService.resolve(config.id, config.type, config.effectiveModel)
        provider.maxOutputTokens = metadata.outputTokens
        provider.reasoningCapability = metadata.toReasoningCapability()
        provider.temperature = if (metadata.supportsCustomTemperature) fixedTemperature(config.effectiveModel) else null
        provider.firstByteTimeoutMs = generalSettingsRepository.firstByteTimeoutMs()
        provider.streamIdleTimeoutMs = generalSettingsRepository.streamIdleTimeoutMs()
        provider.maxNetworkRetries = generalSettingsRepository.maxNetworkRetries()
        return provider
    }
}
