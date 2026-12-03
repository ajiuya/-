package com.aicode.feature.agent.domain.provider

import com.aicode.core.network.HttpRequestBodyTransformed
import com.aicode.core.util.UpstreamErrorBodyCarrier
import com.google.gson.JsonParser
import retrofit2.HttpException

class ThinkingSignatureInvalidException(
    val sourceMessageIds: List<String>,
    val fromMessageId: String?,
    override val upstreamErrorBody: String?,
    cause: Throwable
) : IllegalStateException("Invalid signature in thinking block", cause), UpstreamErrorBodyCarrier

internal data class ThinkingMessageSource(
    val messageId: String,
    val thinkingBlockIndices: Set<Int>,
    val hasSignedThinking: Boolean
)

internal data class ThinkingSignatureError(
    val rawBody: String,
    val messageIndex: String?,
    val contentIndex: String?
) {
    fun toException(
        sources: Map<Int, ThinkingMessageSource>,
        cause: Throwable
    ): ThinkingSignatureInvalidException? {
        if ((cause as? HttpException)?.response()?.raw()?.request?.tag(HttpRequestBodyTransformed::class.java) != null) return null
        val ids = sources.values.filter { it.hasSignedThinking }.map { it.messageId }.distinct()
        if (ids.isEmpty()) return null
        val numericMessageIndex = messageIndex?.takeIf { token -> token.all { it in '0'..'9' } }?.toIntOrNull()
        val numericContentIndex = contentIndex?.takeIf { token -> token.all { it in '0'..'9' } }?.toIntOrNull()
        if (messageIndex != null && numericMessageIndex == null && !messageIndex.isMaskedIndex()) return null
        if (contentIndex != null && numericContentIndex == null && !contentIndex.isMaskedIndex()) return null
        if (numericMessageIndex != null) {
            val source = sources[numericMessageIndex]?.takeIf { it.hasSignedThinking } ?: return null
            if (numericContentIndex != null) {
                if (numericContentIndex !in source.thinkingBlockIndices) return null
                return ThinkingSignatureInvalidException(ids, source.messageId, rawBody, cause)
            }
        } else if (numericContentIndex != null && sources.values.none {
            it.hasSignedThinking && numericContentIndex in it.thinkingBlockIndices
        }) {
            return null
        }
        return ThinkingSignatureInvalidException(ids, null, rawBody, cause)
    }
}

private fun String.isMaskedIndex(): Boolean =
    isNotEmpty() && (lowercase().trim('[', ']', '<', '>') in setOf("redacted", "masked", "n", "m", "x") ||
        all { it == '*' || it == '?' || it == '_' })

private val signaturePosition = Regex("""\bmessages\.([^\s.:]+)\.content\.([^\s.:,;`"'()]+)""")
private val invalidThinkingSignature = Regex("""Invalid (?:`signature` in `thinking`|signature in thinking) block\b""")

internal fun parseThinkingSignatureError(statusCode: Int, rawBody: String?): ThinkingSignatureError? {
    if (statusCode != 400 || rawBody.isNullOrBlank()) return null
    val message = runCatching {
        val error = JsonParser.parseString(rawBody).asJsonObject.getAsJsonObject("error")
        error?.get("message")?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    }.getOrNull() ?: return null
    if (!invalidThinkingSignature.containsMatchIn(message)) return null
    val position = signaturePosition.find(message)
    if (position == null && message.contains("messages.")) return ThinkingSignatureError(rawBody, "invalid", "invalid")
    return ThinkingSignatureError(rawBody, position?.groupValues?.get(1), position?.groupValues?.get(2))
}

internal fun Throwable.thinkingSignatureError(): ThinkingSignatureError? {
    if (this !is HttpException || code() != 400) return null
    return parseThinkingSignatureError(code(), extractRawErrorBody())
}
