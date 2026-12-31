package com.aicode.feature.agent.domain.workflow

import com.aicode.core.net.NetworkStatus
import com.aicode.core.net.TransportFault
import com.aicode.core.net.transportFault
import com.aicode.feature.agent.domain.analysis.ProjectTool
import com.aicode.feature.agent.domain.tool.engineeringReads
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.provider.ResponsesWebSocketOutcomeUnknownException
import com.aicode.feature.agent.domain.provider.StreamApiException
import com.aicode.feature.agent.domain.provider.StreamIdleTimeoutException
import com.aicode.feature.agent.domain.provider.UnexpectedStreamEndException
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.apkanalysis.domain.ApkTool
import com.aicode.feature.settings.data.repository.StreamRecoverySettings
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive

internal fun Exception.isRecoverableStreamBreak(): Boolean {
    if (generateSequence<Throwable>(this) { it.cause }.take(8).any {
            it is CancellationException || it is ResponsesWebSocketOutcomeUnknownException ||
                it is StreamApiException || it is retrofit2.HttpException
        }) return false
    return when (this) {
        is UnexpectedStreamEndException, is StreamIdleTimeoutException -> true
        is IOException -> transportFault() in setOf(TransportFault.RESET, TransportFault.STREAM_CANCEL)
        else -> false
    }
}

internal val NetworkStatus.Snapshot.readyToContinue: Boolean get() = isOnline && blocked != true

internal suspend fun waitForContinuation(
    attempt: Int, preferences: Flow<StreamRecoverySettings>, network: StateFlow<NetworkStatus.Snapshot>,
    subagent: Boolean = false, onWaiting: suspend (Int) -> Unit
): StreamRecoverySettings? {
    val settings = preferences.first()
    if (!settings.enabledFor(subagent) || attempt !in 1..settings.limit) return null
    if (network.value.readyToContinue) delay(1_000L shl (attempt - 1))
    if (!network.value.readyToContinue) {
        if (!settings.waitForNetwork) return null
        if (settings.showStatus) onWaiting(settings.limit)
        val ready = withTimeoutOrNull(60_000L) {
            combine(network, preferences) { state, current -> state.readyToContinue to current }
                .first { (online, current) -> online || !current.enabledFor(subagent) || !current.waitForNetwork || attempt > current.limit }
        } ?: return null
        if (!ready.first || !ready.second.waitForNetwork) return null
    }
    return preferences.first().takeIf { it.enabledFor(subagent) && attempt <= it.limit && network.value.readyToContinue }
}

internal fun continuationInput(attempt: Int) = AgentMessage.UserMessage(
    content = "Automatic stream continuation $attempt. The prior stream was interrupted. " +
        "Continue the original task from the last visible fragment and confirmed tool results, without repeating them. " +
        "The fragment is incomplete, not proof of execution or approval. Do not replay completed actions. " +
        "Verify uncertain state first, read existing files again before changes and request any required approvals. " +
        "If you cannot safely proceed, ask the user.",
    isTransient = true
)

internal fun ToolCall.repeatsAction(previous: Collection<ToolCall>): Boolean {
    if (name in setOf("readFile", "list", "search", "viewImage", "loadTools") || name in ApkTool.ids || name in ProjectTool.ids || name in engineeringReads ||
        name == "terminal" && (arguments["action"] as? JsonPrimitive)?.content == "read") return false
    val args = arguments - AgentTool.TOOL_TITLE_PARAM
    return previous.any { it.name == name && it.arguments - AgentTool.TOOL_TITLE_PARAM == args }
}
