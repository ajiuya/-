package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeStopReason

internal enum class ChrootStopReason(val id: Int) {
    REQUESTED(1), CALLER_CANCELLED(2), TERMINAL_CLOSED(3), ROOT_AUTHORITY_REVOKED(4),
    OWNER_REVOKED(5), PROFILE_REVOKED(6), LEASE_REVOKED(7), SOURCE_REVOKED(8), INSTANCE_STOP(9),
    CONTROL_SEND_FAILED(10), HEARTBEAT_SEND_FAILED(11), INPUT_IO_FAILED(12), OUTPUT_IO_FAILED(13),
    PROTOCOL_FAILED(14), STARTUP_FAILED(15), NATURAL_EXIT(16), TASK_SIGNAL_EXIT(17), HELPER_EXIT(18),
    HELPER_EXIT_FAILED(19), NATIVE_FAILURE(20), NATIVE_STOP(21), JOURNAL_MAINTENANCE(22),
    JOURNAL_UNAVAILABLE(23), CLEANUP_RECEIVED(24), EXPLICIT_SIGNAL(25);

    companion object {
        fun from(reason: LocalRuntimeStopReason): ChrootStopReason = when (reason) {
            LocalRuntimeStopReason.REQUESTED -> REQUESTED
            LocalRuntimeStopReason.CALLER_CANCELLED -> CALLER_CANCELLED
            LocalRuntimeStopReason.TERMINAL_CLOSED -> TERMINAL_CLOSED
            LocalRuntimeStopReason.STARTUP_FAILED -> STARTUP_FAILED
            LocalRuntimeStopReason.SOURCE_REVOKED -> SOURCE_REVOKED
        }
    }
}

internal enum class ChrootControlKind(val id: Int) { GO(1), SIGNAL(2), RESIZE(3), HEARTBEAT(4), STOP(5), WRITE_DECISION(6) }

internal enum class ChrootControlSendResult(val id: Int) { NOT_ATTEMPTED(0), SENT(1), REJECTED(2), ERROR(3) }

internal data class ChrootControlSend(
    val sequence: Long,
    val kind: ChrootControlKind,
    val atMonotonicMs: Long,
    val result: ChrootControlSendResult
) {
    init { require(sequence > 0 && atMonotonicMs >= 0) }
}

internal data class ChrootSignalRequest(
    val signal: Int,
    val atMonotonicMs: Long,
    val result: ChrootControlSendResult
) {
    init { require(signal in setOf(1, 2, 15) && atMonotonicMs >= 0) }
}

internal enum class ChrootNativeStopReason(val id: Int) {
    CONTROL_STOP(1), CONTROL_EOF(2), LEASE_EXPIRED(3), APP_EXITED(4), HELPER_SIGNAL(5),
    COMMAND_TIMEOUT(6), STARTUP_TIMEOUT(7), CONTROLLER_LOST(8), INPUT_CHANNEL_CLOSED(9),
    OUTPUT_CHANNEL_CLOSED(10), SOURCE_REVOKED(11), SUPERVISION_ERROR(12)
}

internal data class ChrootNativeStopEvidence(
    val reason: ChrootNativeStopReason,
    val signal: Int?,
    val errno: Int?,
    val senderPid: Int?
) {
    init {
        require(signal == null || signal in setOf(1, 2, 15))
        require(errno == null || errno in 1..4095)
        require(senderPid == null || senderPid > 0)
    }
}

internal data class ChrootStopAudit(
    val firstReason: ChrootStopReason? = null,
    val firstAtMonotonicMs: Long? = null,
    val lastHeartbeatMonotonicMs: Long? = null,
    val firstSignal: ChrootSignalRequest? = null,
    val lastControl: ChrootControlSend? = null,
    val nativeStop: ChrootNativeStopEvidence? = null
) {
    init {
        require((firstReason == null) == (firstAtMonotonicMs == null))
        require(firstAtMonotonicMs == null || firstAtMonotonicMs >= 0)
        require(lastHeartbeatMonotonicMs == null || lastHeartbeatMonotonicMs >= 0)
    }

    fun merge(next: ChrootStopAudit?): ChrootStopAudit {
        if (next == null) return this
        return ChrootStopAudit(
            firstReason ?: next.firstReason,
            firstAtMonotonicMs ?: next.firstAtMonotonicMs,
            listOfNotNull(lastHeartbeatMonotonicMs, next.lastHeartbeatMonotonicMs).maxOrNull(),
            firstSignal ?: next.firstSignal,
            if ((next.lastControl?.sequence ?: 0) > (lastControl?.sequence ?: 0)) next.lastControl else lastControl,
            nativeStop ?: next.nativeStop
        )
    }

    fun summary(): String = buildString {
        append(";stopReason=").append(firstReason?.name ?: "UNRECORDED")
        firstAtMonotonicMs?.let { append(";stopAtMonotonicMs=").append(it) }
        lastHeartbeatMonotonicMs?.let { append(";lastHeartbeatMonotonicMs=").append(it) }
        firstSignal?.let {
            append(";requestedSignal=").append(it.signal)
            append(";signalAtMonotonicMs=").append(it.atMonotonicMs)
            append(";signalSend=").append(it.result.name)
        }
        lastControl?.let {
            append(";lastControl=").append(it.kind.name)
            append(";controlSend=").append(it.result.name)
            append(";controlAtMonotonicMs=").append(it.atMonotonicMs)
        }
        nativeStop?.let {
            append(";nativeStop=").append(it.reason.name)
            it.signal?.let { signal -> append(";nativeSignal=").append(signal) }
            it.errno?.let { errno -> append(";nativeStopErrno=").append(errno) }
            it.senderPid?.let { pid -> append(";nativeSenderPid=").append(pid) }
        }
    }
}

internal class ChrootStopAuditRecorder(private val clock: () -> Long) {
    private val gate = Any()
    private var audit = ChrootStopAudit()
    private var controlSequence = 0L

    fun recordReason(reason: ChrootStopReason) = synchronized(gate) {
        if (audit.firstReason == null) audit = audit.copy(firstReason = reason, firstAtMonotonicMs = now())
    }

    fun recordControl(kind: ChrootControlKind, result: ChrootControlSendResult, signal: Int? = null) = synchronized(gate) {
        val at = now()
        if (controlSequence != Long.MAX_VALUE) controlSequence++
        audit = audit.copy(
            lastHeartbeatMonotonicMs = if (kind == ChrootControlKind.HEARTBEAT && result == ChrootControlSendResult.SENT) at
                else audit.lastHeartbeatMonotonicMs,
            firstSignal = audit.firstSignal ?: signal?.let { ChrootSignalRequest(it, at, result) },
            lastControl = ChrootControlSend(controlSequence, kind, at, result)
        )
    }

    fun recordNativeStop(evidence: ChrootNativeStopEvidence): Boolean = synchronized(gate) {
        if (audit.nativeStop != null) false else {
            if (audit.firstReason == null) audit = audit.copy(firstReason = ChrootStopReason.NATIVE_STOP, firstAtMonotonicMs = now())
            audit = audit.copy(nativeStop = evidence)
            true
        }
    }

    fun snapshot(): ChrootStopAudit = synchronized(gate) { audit }

    private fun now(): Long = clock().coerceAtLeast(0L)
}
