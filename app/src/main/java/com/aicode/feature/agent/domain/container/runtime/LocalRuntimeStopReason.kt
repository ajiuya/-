package com.aicode.feature.agent.domain.container.runtime

enum class LocalRuntimeStopReason {
    REQUESTED, CALLER_CANCELLED, TERMINAL_CLOSED, STARTUP_FAILED, SOURCE_REVOKED
}
