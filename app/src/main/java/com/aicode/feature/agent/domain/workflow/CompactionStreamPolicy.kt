package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.model.ReasoningEffort
import com.aicode.feature.agent.domain.provider.AIProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AnthropicAdapter
import com.aicode.feature.agent.domain.provider.GeminiAdapter
import com.aicode.feature.agent.domain.provider.OpenAIAdapter
import com.aicode.feature.agent.domain.provider.EnrichedHttpException
import com.aicode.feature.agent.domain.provider.ReasoningLearning
import com.aicode.feature.agent.domain.provider.ResponsesWebSocketOutcomeUnknownException
import com.aicode.feature.agent.domain.provider.StreamApiException
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import retrofit2.HttpException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal data class CompactionStreamPolicy(
    val attemptsPerBlock: Int = 2,
    val truncationAttemptsPerBlock: Int = 6,
    val maxAttempts: Int = 32,
    val materialTokens: Int = CompactionSummaryPolicy.MAX_MATERIAL_TOKENS,
    val firstChunkTimeoutMs: Long = 120_000,
    val idleTimeoutMs: Long = 120_000,
    val totalTimeoutMs: Long = 35 * 60_000,
    val progressIntervalMs: Long = 250,
    val heartbeatIntervalMs: Long = 1_000,
    val recordTimeoutMs: Long = 2_000,
    val retryDelayMs: Long = 1_000,
) {
    init {
        require(attemptsPerBlock in 1..2 && truncationAttemptsPerBlock in 1..6 && maxAttempts in 1..32 && materialTokens > 0)
        require(firstChunkTimeoutMs > 0 && idleTimeoutMs > 0 && totalTimeoutMs > 0)
        require(progressIntervalMs > 0 && heartbeatIntervalMs > 0 && recordTimeoutMs > 0 && retryDelayMs >= 0)
    }
}

/** 不携带上游正文或异常 cause，message 只允许固定安全码。 */
internal class CompactionStreamException(
    val code: String,
    val retryable: Boolean = false,
    val detail: CompactionFailureDetail? = null
) : Exception(code)

internal object CompactionStreamErrors {
    private const val SENSITIVE_WORDS_DETECTED = "sensitive_words_detected"

    fun classify(error: Throwable): CompactionStreamException {
        if (error is CompactionStreamException) return error
        if (error is CancellationException) return CompactionStreamException("compaction_cancelled")
        val chain = generateSequence(error) { it.cause }.take(8).toList()
        if (chain.any { it is ResponsesWebSocketOutcomeUnknownException }) {
            return CompactionStreamException("compaction_ws_outcome_unknown")
        }
        val http = chain.firstNotNullOfOrNull {
            when (it) {
                is EnrichedHttpException -> it.statusCode
                is HttpException -> it.code()
                else -> null
            }
        }
        if (http != null) {
            val source = chain.filterIsInstance<EnrichedHttpException>().firstOrNull { it.statusCode == http }
            val detail = if (source?.isContentBlocked() == true) {
                CompactionFailureDetail.ContentBlocked
            } else when (http) {
                400, 402, 404, 413, 422, 429 -> safeDetail(source?.message) ?: safeDetail(source?.upstreamErrorBody)
                else -> null
            }
            return CompactionStreamException(
                "compaction_http_$http", http == 408 || http == 429 || http == 499 || http in 500..599, detail
            )
        }
        chain.filterIsInstance<StreamApiException>().firstOrNull()?.let {
            return when (it.code?.lowercase()) {
                "rate_limit_exceeded", "rate_limit_error", "too_many_requests" ->
                    CompactionStreamException("compaction_http_429", true)
                "server_error", "internal_error", "server_is_overloaded", "overloaded" ->
                    CompactionStreamException("compaction_http_503", true)
                "upstream_ws_outcome_unknown" -> CompactionStreamException("compaction_upstream_interrupted", true)
                else -> CompactionStreamException("compaction_invalid_response", detail = safeDetail(it.code) ?: safeDetail(it.message))
            }
        }
        if (chain.any { it is IOException }) return CompactionStreamException("compaction_io", true)
        return CompactionStreamException("compaction_failed")
    }

    private fun EnrichedHttpException.isContentBlocked(): Boolean {
        val reason = message?.take(4096)?.removePrefix("HTTP $statusCode: ")?.substringBefore(" (request id:")
        if (reason.equals(SENSITIVE_WORDS_DETECTED, ignoreCase = true)) return true
        val raw = upstreamErrorBody?.takeIf { it.length <= 4096 } ?: return false
        val root = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull() ?: return false
        val error = root.get("error")?.takeIf { it.isJsonObject }?.asJsonObject ?: root
        val code = error.get("code")?.takeIf { it.isJsonPrimitive } ?: error.get("message")
        return code?.takeIf { it.isJsonPrimitive }?.asString.equals(SENSITIVE_WORDS_DETECTED, ignoreCase = true)
    }

    private val effortParameter = Regex("""\breasoning[ ._]effort\b""")
    private val effortValue = Regex(
        """\b(?:reasoning[ ._]effort|level|unsupported value)\b['"`]?\s*[:=]?\s*['"`]?([a-z]+)(?=['"`\s;,.]|$)"""
    )

    private fun safeDetail(raw: String?): CompactionFailureDetail? {
        val text = raw?.take(4096)?.replace("\\\"", "\"")?.lowercase() ?: return null
        if (text == SENSITIVE_WORDS_DETECTED) return CompactionFailureDetail.ContentBlocked
        val supported = ReasoningLearning.parseSupportedLevels(text).orEmpty()
        val rejected = effortValue.findAll(text)
            .mapNotNull { ReasoningEffort.fromApiValue(it.groupValues[1]) }.firstOrNull()
        val unsupported = "does not support" in text || "not supported" in text || "unsupported" in text || "invalid" in text
        return when {
            (effortParameter.containsMatchIn(text) && (unsupported || supported.isNotEmpty())) ||
                (rejected != null && supported.isNotEmpty()) ->
                CompactionFailureDetail.UnsupportedReasoningEffort(rejected, supported.filterNot { it == rejected })
            "context_length_exceeded" in text || "context_window_exceeded" in text || "maximum context length" in text ->
                CompactionFailureDetail.ContextLimit
            "model_not_found" in text || "model not found" in text -> CompactionFailureDetail.ModelNotFound
            "insufficient_quota" in text || "quota_exceeded" in text || "exceeded your current quota" in text ->
                CompactionFailureDetail.QuotaExceeded
            else -> null
        }
    }

    fun validate(response: AIResponse) {
        if (response.isTruncated) throw CompactionStreamException("compaction_truncated", retryable = true)
        val code = when {
            response.isAborted -> "compaction_aborted"
            response.toolCalls.isNotEmpty() -> "compaction_tools"
            response.images.isNotEmpty() -> "compaction_images"
            response.content.isBlank() -> "compaction_empty"
            response.stopReason.isNullOrBlank() -> "compaction_missing_stop"
            response.stopReason !in setOf("stop", "end_turn", "STOP", "completed") -> "compaction_invalid_response"
            else -> null
        }
        if (code != null) throw CompactionStreamException(code)
    }
}

internal class CompactionStreamOwners {
    private class Owner(val job: Job, var cancellable: Boolean = true)
    private val jobs = ConcurrentHashMap<String, Owner>()

    suspend fun <T> run(sessionId: String?, block: suspend () -> T): T = coroutineScope {
        currentCoroutineContext().ensureActive()
        val owner = Owner(currentCoroutineContext().job)
        if (sessionId != null && jobs.putIfAbsent(sessionId, owner) != null) {
            throw CompactionStreamException("compaction_busy")
        }
        try {
            block()
        } finally {
            if (sessionId != null) jobs.remove(sessionId, owner)
        }
    }

    fun isActive(sessionId: String): Boolean = jobs.containsKey(sessionId)

    fun cancel(sessionId: String): Boolean {
        var cancelled = false
        // 与关闭取消位串行，避免检查后延迟到原子保存阶段才取消。
        jobs.computeIfPresent(sessionId) { _, owner ->
            if (owner.cancellable && owner.job.isActive) {
                cancelled = true
                owner.job.cancel(CancellationException("compaction_cancelled"))
            }
            owner
        }
        return cancelled
    }

    fun finishCancelable(sessionId: String?, owner: Job) {
        if (sessionId != null) jobs.computeIfPresent(sessionId) { _, entry ->
            if (entry.job === owner) entry.cancellable = false
            entry
        }
    }
}

internal class CompactionStreamProviderSettings(private val provider: AIProvider) {
    val outputLimit = provider.maxOutputTokens
    val requestOutputLimit = provider.requestOutputTokenLimit
    private val retries = provider.maxNetworkRetries
    private val switcher = provider.keySwitcher
    private val firstByte = provider.firstByteTimeoutMs
    private val idle = provider.streamIdleTimeoutMs
    private val reasoningCapability = provider.reasoningCapability

    fun parallelProvider(): AIProvider? {
        if (provider.maxConcurrentRequests == 1 || provider.keySwitcher != null) return null
        val peer = when (provider) {
            is OpenAIAdapter -> provider.compactionPeer() ?: return null
            is AnthropicAdapter -> provider.compactionPeer()
            is GeminiAdapter -> provider.compactionPeer()
            else -> return null
        }
        // 沿用已选条目和同一个并发门，不再触发供应商选取或轮换。
        peer.apiKey = provider.apiKey
        peer.keyEntry = provider.keyEntry
        peer.baseUrl = provider.baseUrl
        peer.useFullUrl = provider.useFullUrl
        peer.useResponseApi = provider.useResponseApi
        peer.model = provider.model
        peer.providerId = provider.providerId
        peer.logSessionId = provider.logSessionId
        peer.customHeaders = provider.customHeaders.toMap()
        peer.requestConcurrencyLimiter = provider.requestConcurrencyLimiter
        peer.maxConcurrentRequests = provider.maxConcurrentRequests
        peer.temperature = provider.temperature
        peer.reasoningCapability = provider.reasoningCapability
        peer.maxOutputTokens = provider.maxOutputTokens
        peer.requestOutputTokenLimit = provider.requestOutputTokenLimit
        peer.maxNetworkRetries = provider.maxNetworkRetries
        peer.firstByteTimeoutMs = provider.firstByteTimeoutMs
        peer.streamIdleTimeoutMs = provider.streamIdleTimeoutMs
        return peer
    }

    fun apply(output: Int, policy: CompactionStreamPolicy) {
        provider.maxOutputTokens = output
        provider.requestOutputTokenLimit = output
        provider.maxNetworkRetries = 0
        provider.keySwitcher = null
        provider.firstByteTimeoutMs = policy.firstChunkTimeoutMs
        provider.streamIdleTimeoutMs = policy.idleTimeoutMs
    }

    fun restore() {
        provider.maxOutputTokens = outputLimit
        provider.requestOutputTokenLimit = requestOutputLimit
        provider.maxNetworkRetries = retries
        provider.keySwitcher = switcher
        provider.firstByteTimeoutMs = firstByte
        provider.streamIdleTimeoutMs = idle
        provider.reasoningCapability = reasoningCapability
    }
}
