package com.aicode.feature.agent.domain.container.chroot

internal object ChrootRuntimeTimeouts {
    const val PTY_LEASE_MS = 60_000
    const val STDIO_LEASE_MS = 15_000
    const val CLEANUP_TIMEOUT_MS = 10_000L
    const val CLEANUP_AWAIT_TIMEOUT_MS = CLEANUP_TIMEOUT_MS + 2_000L

    fun heartbeatIntervalMs(leaseMs: Int): Long = (leaseMs / 3L).coerceIn(1_000L, 5_000L)
}
