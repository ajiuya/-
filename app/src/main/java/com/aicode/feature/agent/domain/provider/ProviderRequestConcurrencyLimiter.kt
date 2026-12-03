package com.aicode.feature.agent.domain.provider

import com.aicode.feature.settings.domain.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class ProviderRequestConcurrencyLimiter @Inject constructor() {
    private val lock = Any()
    private val gates = mutableMapOf<String, Gate>()

    suspend fun <T> withPermit(
        providerId: String,
        maxConcurrentRequests: Int = DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS,
        onQueued: suspend (Int) -> Unit = {},
        onAdmitted: suspend () -> Unit = {},
        block: suspend () -> T
    ): T {
        val waiter = Waiter()
        val admission = synchronized(lock) {
            val gate = if (providerId.isBlank()) Gate(0) else gates.getOrPut(providerId) { Gate(0) }
            gate.limit = if (providerId.isBlank()) 0 else maxConcurrentRequests.coerceAtLeast(0)
            val requestsAhead = gate.activeRequests + gate.waiters.size
            gate.waiters.addLast(waiter)
            val granted = drain(gate)
            Admission(gate, requestsAhead.takeUnless { waiter.granted }, granted)
        }
        return try {
            admission.granted.forEach { it.admitted.complete(Unit) }
            admission.requestsAhead?.let { onQueued(it) }
            waiter.admitted.await()
            currentCoroutineContext().ensureActive()
            onAdmitted()
            currentCoroutineContext().ensureActive()
            block()
        } finally {
            val granted = synchronized(lock) {
                val gate = admission.gate
                if (waiter.granted) gate.activeRequests-- else gate.waiters.remove(waiter)
                val next = drain(gate)
                if (gate.activeRequests == 0 && gate.waiters.isEmpty() && gates[providerId] === gate) {
                    gates.remove(providerId)
                }
                next
            }
            granted.forEach { it.admitted.complete(Unit) }
        }
    }

    private fun drain(gate: Gate): List<Waiter> = buildList {
        while (gate.waiters.isNotEmpty() && (gate.limit == 0 || gate.activeRequests < gate.limit)) {
            val next = gate.waiters.removeFirst()
            next.granted = true
            gate.activeRequests++
            add(next)
        }
    }

    private class Gate(var limit: Int) {
        var activeRequests = 0
        val waiters = ArrayDeque<Waiter>()
    }

    private class Waiter {
        val admitted = CompletableDeferred<Unit>()
        var granted = false
    }

    private class Admission(val gate: Gate, val requestsAhead: Int?, val granted: List<Waiter>)
}
