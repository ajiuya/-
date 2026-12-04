package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeStopReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive

internal class ChrootProcessCancellation(
    private val owner: Job?,
    private val stopProcess: (LocalRuntimeStopReason) -> Unit
) {
    private enum class Ownership { CALLER, TERMINAL, STOPPED }

    private val gate = Any()
    private var ownership = Ownership.CALLER
    private var cancellation: DisposableHandle? = null

    init {
        @OptIn(InternalCoroutinesApi::class)
        val registration = owner?.invokeOnCompletion(onCancelling = true, invokeImmediately = true) { cause ->
            if (cause != null) stop(LocalRuntimeStopReason.CALLER_CANCELLED, callerOnly = true)
        }
        val retained = synchronized(gate) {
            if (ownership == Ownership.CALLER) {
                cancellation = registration
                true
            } else false
        }
        if (!retained) registration?.dispose()
    }

    fun retainForTerminal(checkCurrent: () -> Unit) {
        val registration = synchronized(gate) {
            requireCallerOwnership()
            owner?.ensureActive()
            checkCurrent()
            owner?.ensureActive()
            requireCallerOwnership()
            ownership = Ownership.TERMINAL
            cancellation.also { cancellation = null }
        }
        registration?.dispose()
    }

    fun stop(reason: LocalRuntimeStopReason) = stop(reason, callerOnly = false)

    private fun stop(reason: LocalRuntimeStopReason, callerOnly: Boolean) {
        val registration = synchronized(gate) {
            if (ownership == Ownership.STOPPED || callerOnly && ownership != Ownership.CALLER) return
            ownership = Ownership.STOPPED
            cancellation.also { cancellation = null }
        }
        registration?.dispose()
        stopProcess(reason)
    }

    fun dispose() {
        val registration = synchronized(gate) { cancellation.also { cancellation = null } }
        registration?.dispose()
    }

    private fun requireCallerOwnership() {
        if (ownership != Ownership.CALLER) throw CancellationException("CHROOT process ownership is no longer available")
    }
}
