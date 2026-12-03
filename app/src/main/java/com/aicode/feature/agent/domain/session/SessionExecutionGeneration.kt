package com.aicode.feature.agent.domain.session

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

class SessionExecutionGeneration(val sessionId: String, val generation: Long) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SessionExecutionGeneration>

    fun forSession(id: String?): Long? = generation.takeIf { id != null && id == sessionId }
}
