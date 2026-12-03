package com.aicode.feature.agent.domain.provider

import java.io.IOException
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.ExperimentalCoroutinesApi

@OptIn(ExperimentalCoroutinesApi::class)
class ResponsesWebSocketOutcomeUnknownException(cause: Throwable? = null) :
    IOException("responses_websocket_outcome_unknown", cause),
    CopyableThrowable<ResponsesWebSocketOutcomeUnknownException> {
    override fun createCopy(): ResponsesWebSocketOutcomeUnknownException? = null
}

internal class ResponsesWebSocketProtocolException :
    IOException("responses_websocket_protocol_error")

internal class ResponsesWebSocketHooksActiveException : Exception("responses_websocket_http_hooks_active")
