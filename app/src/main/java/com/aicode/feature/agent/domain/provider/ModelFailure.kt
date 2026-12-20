package com.aicode.feature.agent.domain.provider

import android.content.Context
import androidx.annotation.StringRes
import com.aicode.R
import com.aicode.core.net.isConnectionReset
import retrofit2.HttpException
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

private enum class ModelFailureKind(@StringRes val reason: Int? = null) {
    WEBSOCKET_OUTCOME_UNKNOWN,
    EOF(R.string.agent_error_stream_eof),
    HTTP2_STREAM_CANCEL(R.string.agent_error_http2_cancel),
    CONNECTION_RESET(R.string.retry_error_connection_reset),
    MISSING_TERMINAL(R.string.agent_error_stream_no_terminal),
    FIRST_CONTENT_TIMEOUT(R.string.retry_error_first_content_timeout),
    STREAM_IDLE_TIMEOUT(R.string.retry_error_stream_idle_timeout),
    BAD_GATEWAY(R.string.agent_error_bad_gateway),
    SERVICE_UNAVAILABLE(R.string.agent_error_service_unavailable),
    SERVER_ERROR(R.string.agent_error_http_server),
    HTTP_ERROR,
    THINKING_SIGNATURE_INVALID,
    STREAM_API_ERROR,
    TIMEOUT,
    DNS_FAILED,
    CONNECT_FAILED,
    TLS_ERROR,
    NETWORK,
    UNKNOWN
}

private data class ModelFailure(val kind: ModelFailureKind, val status: Int? = null, val timeoutMs: Long? = null)

private fun httpFailure(status: Int): ModelFailure {
    val kind = when (status) {
        502 -> ModelFailureKind.BAD_GATEWAY
        503 -> ModelFailureKind.SERVICE_UNAVAILABLE
        in 500..599 -> ModelFailureKind.SERVER_ERROR
        else -> ModelFailureKind.HTTP_ERROR
    }
    return ModelFailure(kind, status)
}

private val streamCancel = Regex("""\bstream was reset: CANCEL\b""", RegexOption.IGNORE_CASE)
private val streamEof = Regex("""\b(?:EOF|unexpected end of stream)\b""", RegexOption.IGNORE_CASE)

private fun Throwable.modelFailure(): ModelFailure {
    val causes = generateSequence(this) { it.cause }.take(8).toList()
    if (causes.any { it is ResponsesWebSocketOutcomeUnknownException }) {
        return ModelFailure(ModelFailureKind.WEBSOCKET_OUTCOME_UNKNOWN)
    }
    for (error in causes) {
        when (error) {
            is ThinkingSignatureInvalidException -> return ModelFailure(ModelFailureKind.THINKING_SIGNATURE_INVALID)
            is StreamApiException -> return ModelFailure(ModelFailureKind.STREAM_API_ERROR)
            is EnrichedHttpException -> return httpFailure(error.statusCode)
            is HttpException -> return httpFailure(error.code())
            is FirstContentTimeoutException -> return ModelFailure(ModelFailureKind.FIRST_CONTENT_TIMEOUT, timeoutMs = error.timeoutMs)
            is StreamIdleTimeoutException -> return ModelFailure(ModelFailureKind.STREAM_IDLE_TIMEOUT, timeoutMs = error.timeoutMs)
            is UnexpectedStreamEndException -> return ModelFailure(ModelFailureKind.MISSING_TERMINAL)
            is EOFException -> return ModelFailure(ModelFailureKind.EOF)
            is SocketTimeoutException -> return ModelFailure(ModelFailureKind.TIMEOUT)
            is UnknownHostException -> return ModelFailure(ModelFailureKind.DNS_FAILED)
            is ConnectException -> return ModelFailure(ModelFailureKind.CONNECT_FAILED)
            is SSLException -> return ModelFailure(ModelFailureKind.TLS_ERROR)
            is IOException -> {
                val text = error.message.orEmpty()
                if (streamCancel.containsMatchIn(text)) return ModelFailure(ModelFailureKind.HTTP2_STREAM_CANCEL)
                if (streamEof.containsMatchIn(text)) return ModelFailure(ModelFailureKind.EOF)
                if (error.isConnectionReset() || text.equals("reset", ignoreCase = true)) {
                    return ModelFailure(ModelFailureKind.CONNECTION_RESET)
                }
            }
        }
    }
    return ModelFailure(if (causes.any { it is IOException }) ModelFailureKind.NETWORK else ModelFailureKind.UNKNOWN)
}

internal fun Throwable.modelFailureMessage(context: Context): String {
    val failure = modelFailure()
    if (failure.kind == ModelFailureKind.WEBSOCKET_OUTCOME_UNKNOWN) {
        return context.getString(R.string.provider_response_websocket_outcome_unknown)
    }
    val reason = failure.kind.reason?.let { id ->
        if (failure.status != null) context.getString(id, failure.status) else context.getString(id)
    } ?: message?.takeUnless { it.isBlank() || it.trim().equals("null", ignoreCase = true) }
        ?: context.getString(R.string.common_error_unknown)
    return context.getString(R.string.agent_llm_call_failed, reason)
}

internal fun Throwable.modelFailureDiagnostic(): String {
    val failure = modelFailure()
    return buildString {
        append("kind=").append(failure.kind.name)
        failure.status?.let { append(" status=").append(it) }
        failure.timeoutMs?.let { append(" timeoutMs=").append(it) }
    }
}
