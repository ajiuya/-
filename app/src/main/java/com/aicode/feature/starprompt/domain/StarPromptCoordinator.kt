package com.aicode.feature.starprompt.domain

import android.os.SystemClock
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.plan.PlanApprovalManager
import com.aicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.aicode.feature.agent.presentation.AgentUIState
import com.aicode.feature.agent.presentation.runtime.AgentRunManager
import com.aicode.feature.credentials.data.CredentialRequestBridge
import com.aicode.feature.plugin.overlay.AppForegroundMonitor
import com.aicode.feature.plugin.runtime.PluginApprovalCoordinator
import com.aicode.feature.starprompt.data.StarPromptRecord
import com.aicode.feature.starprompt.data.StarPromptRepository
import com.aicode.feature.starprompt.data.StarPromptStatus
import com.aicode.feature.starprompt.data.StarPromptStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

data class StarPromptUiGate(
    val agreementAccepted: Boolean = false,
    val onboardingActive: Boolean = true,
    val updateDialogVisible: Boolean = false,
    val pluginActionPending: Boolean = false,
    val activeSlotPageOpen: Boolean = false,
    val drawerOpen: Boolean = false,
    val currentRoute: String? = null,
    val activityResumed: Boolean = false,
    val interactionInProgress: Boolean = false
) {
    fun allowsPrompt(manual: Boolean = false): Boolean =
        activityResumed && agreementAccepted && !onboardingActive && !updateDialogVisible &&
            !interactionInProgress && !pluginActionPending && !activeSlotPageOpen && !drawerOpen &&
            (manual || currentRoute == CHAT_ROUTE)

    companion object {
        const val CHAT_ROUTE = "chat"
    }
}

@Singleton
class StarPromptCoordinator internal constructor(
    private val store: StarPromptStore,
    private val aiBusyFlow: Flow<Boolean>,
    private val isForegroundFlow: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val elapsedRealtimeMs: () -> Long,
    private val wallClockMs: () -> Long,
    private val triggerThresholdMs: Long = StarPromptRepository.TRIGGER_FOREGROUND_MS,
    private val foregroundSettleMs: Long = DEFAULT_FOREGROUND_SETTLE_MS,
    private val persistIntervalMs: Long = DEFAULT_PERSIST_INTERVAL_MS,
    private val idleDebounceMs: Long = DEFAULT_IDLE_DEBOUNCE_MS
) {
    @Inject
    constructor(
        repository: StarPromptRepository,
        agentRunManager: AgentRunManager,
        toolPermissionManager: ToolPermissionManager,
        askUserQuestionManager: AskUserQuestionManager,
        planApprovalManager: PlanApprovalManager,
        pluginApprovalCoordinator: PluginApprovalCoordinator,
        credentialRequestBridge: CredentialRequestBridge,
        appForegroundMonitor: AppForegroundMonitor
    ) : this(
        store = repository,
        aiBusyFlow = combineAiBusyFlow(
            agentRunManager, toolPermissionManager, askUserQuestionManager,
            planApprovalManager, pluginApprovalCoordinator, credentialRequestBridge
        ),
        isForegroundFlow = appForegroundMonitor.isForeground,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
        elapsedRealtimeMs = { SystemClock.elapsedRealtime() },
        wallClockMs = { System.currentTimeMillis() }
    )

    companion object {
        const val GITHUB_REPO_URL = "https://github.com/jieapi/aicode"
        const val DEFAULT_FOREGROUND_SETTLE_MS = 30_000L
        const val DEFAULT_PERSIST_INTERVAL_MS = 30_000L
        const val DEFAULT_IDLE_DEBOUNCE_MS = 1_500L
        private const val TAG = "StarPromptCoordinator"

        internal fun combineAiBusyFlow(
            manager: AgentRunManager,
            tools: ToolPermissionManager,
            questions: AskUserQuestionManager,
            plans: PlanApprovalManager,
            plugins: PluginApprovalCoordinator,
            credentials: CredentialRequestBridge
        ): Flow<Boolean> = combine(
            listOf(
                manager.agentStates.map { states ->
                    states.values.any { it is AgentUIState.Loading || it is AgentUIState.Streaming }
                },
                manager.queuedRequests.map { queues -> queues.values.any { it.isNotEmpty() } },
                manager.requestQueueStates.map { it.isNotEmpty() },
                manager.compactingSessions.map { sessions -> sessions.values.any { it } },
                manager.recovering,
                manager.recoveryBusySessions.map { it.isNotEmpty() },
                manager.subAgentWaitingSlots.map { it.isNotEmpty() },
                manager.approvalSessionIds.map { it.isNotEmpty() },
                manager.runningCommandSessions.map { it.isNotEmpty() },
                manager.runningTools.map { sessions -> sessions.values.any { it.isNotEmpty() } },
                tools.pendingRequest.map { it != null },
                tools.awaitingSessionIds.map { it.isNotEmpty() },
                questions.pendingQuestion.map { it != null },
                plans.pendingPlan.map { it != null },
                plans.awaitingSessionIds.map { it.isNotEmpty() },
                plugins.pending.map { it != null },
                credentials.request.map { it != null }
            )
        ) { busy -> busy.any { it } }.distinctUntilChanged()
    }

    private enum class Action { SNOOZE, STAR, DISMISS }

    private val lock = Any()
    private var uiGate = StarPromptUiGate()
    private var record: StarPromptRecord? = null
    private var busy = true
    private var foreground = false
    private var foregroundEnteredElapsedMs: Long? = null
    private var lastPersistedElapsedMs: Long? = null
    private var ticker: Job? = null
    private var pendingAction: Action? = null
    private val changes = MutableStateFlow(0L)
    private val mutableVisible = MutableStateFlow(false)
    private val mutableManual = MutableStateFlow(false)
    val dialogVisible: StateFlow<Boolean> = mutableVisible.asStateFlow()
    val isManualPrompt: StateFlow<Boolean> = mutableManual.asStateFlow()

    init {
        require(persistIntervalMs > 0L)
        require(foregroundSettleMs >= 0L && idleDebounceMs >= 0L && triggerThresholdMs > 0L)
        scope.launch {
            try {
                store.recordFlow.collect { latest ->
                    synchronized(lock) {
                        acceptRecord(latest)
                        changed()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                FileLogger.e(TAG, "Unable to read star prompt preferences", failure)
            } finally {
                synchronized(lock) {
                    record = null
                    hide()
                    changed()
                }
            }
        }
        scope.launch {
            try {
                aiBusyFlow.collect { latest ->
                    synchronized(lock) {
                        busy = latest
                        revokeIfUnsafe()
                        changed()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                FileLogger.e(TAG, "Unable to observe star prompt busy state", failure)
            } finally {
                synchronized(lock) {
                    busy = true
                    hide()
                    changed()
                }
            }
        }
        startForegroundTracking()
        scope.launch {
            changes.collectLatest {
                val ready = synchronized(lock) {
                    revokeIfUnsafe()
                    canTriggerAutomatically()
                }
                if (!ready) return@collectLatest
                delay(idleDebounceMs)
                synchronized(lock) {
                    if (canTriggerAutomatically()) {
                        mutableManual.value = false
                        mutableVisible.value = true
                    }
                }
            }
        }
    }

    fun updateUiGate(gate: StarPromptUiGate) {
        synchronized(lock) {
            val previous = uiGate
            uiGate = gate
            revokeIfUnsafe()
            if (previous != gate) changed()
        }
    }

    fun clearUiGate(gate: StarPromptUiGate) {
        synchronized(lock) {
            if (uiGate !== gate) return
            uiGate = StarPromptUiGate()
            hide()
            changed()
        }
    }

    fun showManual() {
        synchronized(lock) {
            if (mutableVisible.value || !safeToShow(manual = true)) return
            mutableManual.value = true
            mutableVisible.value = true
            changed()
        }
    }

    fun onGoToStar() = close(Action.STAR)

    fun onDismissForever() = close(Action.DISMISS)

    fun onSnooze() {
        synchronized(lock) {
            if (!mutableVisible.value) return
            if (mutableManual.value) {
                hide()
                changed()
                return
            }
            close(Action.SNOOZE)
        }
    }

    private fun close(action: Action) {
        val (now, snoozeCount) = synchronized(lock) {
            if (!mutableVisible.value || pendingAction != null) return
            // Keep auto eligibility closed until the write and its fresh snapshot both finish.
            pendingAction = action
            hide()
            changed()
            wallClockMs() to (record?.snoozeCount ?: 0)
        }
        scope.launch {
            try {
                when (action) {
                    Action.SNOOZE -> store.markSnoozed(now)
                    Action.STAR -> store.markStarred()
                    Action.DISMISS -> store.markDismissed()
                }
                val latest = store.recordFlow.first { snapshot ->
                    when (action) {
                        Action.SNOOZE -> snapshot.status == StarPromptStatus.SNOOZED &&
                            (snapshot.snoozeCount > snoozeCount || snoozeCount == Int.MAX_VALUE)
                        Action.STAR -> snapshot.status == StarPromptStatus.STARRED
                        Action.DISMISS -> snapshot.status == StarPromptStatus.DISMISSED
                    }
                }
                synchronized(lock) {
                    acceptRecord(latest)
                    pendingAction = null
                    changed()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                FileLogger.e(TAG, "Unable to persist star prompt choice", failure)
            }
        }
    }

    private fun startForegroundTracking() {
        scope.launch {
            isForegroundFlow.collect { active ->
                val delta = synchronized(lock) {
                    foreground = active
                    val duration = if (active) {
                        val now = elapsedRealtimeMs()
                        foregroundEnteredElapsedMs = now
                        lastPersistedElapsedMs = now
                        0L
                    } else {
                        val remaining = elapsedSinceCheckpoint()
                        foregroundEnteredElapsedMs = null
                        lastPersistedElapsedMs = null
                        remaining
                    }
                    revokeIfUnsafe()
                    changed()
                    duration
                }
                ticker?.cancel()
                ticker = null
                persistDuration(delta)
                if (active) {
                    ticker = scope.launch {
                        while (isActive && isForegroundFlow.value) {
                            delay(synchronized(lock) { nextWakeupDelayMs() })
                            val duration = synchronized(lock) {
                                if (!foreground || !isForegroundFlow.value) return@synchronized 0L
                                val elapsed = elapsedSinceCheckpoint()
                                lastPersistedElapsedMs = elapsedRealtimeMs()
                                changed()
                                elapsed
                            }
                            persistDuration(duration)
                        }
                    }
                }
            }
        }
    }

    private fun persistDuration(delta: Long) {
        if (delta <= 0L) return
        scope.launch {
            try {
                store.addForegroundDuration(delta)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                FileLogger.e(TAG, "Unable to persist foreground duration", failure)
            }
        }
    }

    private fun nextWakeupDelayMs(): Long {
        val elapsed = elapsedRealtimeMs()
        val entered = foregroundEnteredElapsedMs ?: elapsed
        val candidates = mutableListOf(persistIntervalMs)
        val settleRemaining = foregroundSettleMs - (elapsed - entered)
        if (settleRemaining > 0L) candidates += settleRemaining
        record?.let { current ->
            val remaining = when (current.status) {
                StarPromptStatus.TRACKING -> triggerThresholdMs -
                    current.accumulatedForegroundMs - elapsedSinceCheckpoint()
                StarPromptStatus.SNOOZED -> current.nextPromptAtMs - wallClockMs()
                StarPromptStatus.STARRED, StarPromptStatus.DISMISSED -> 0L
            }
            if (remaining > 0L) candidates += remaining
        }
        return candidates.min().coerceAtLeast(1L)
    }

    private fun elapsedSinceCheckpoint(): Long = lastPersistedElapsedMs?.let {
        (elapsedRealtimeMs() - it).coerceAtLeast(0L)
    } ?: 0L

    private fun safeToShow(manual: Boolean): Boolean =
        record != null && foreground && isForegroundFlow.value && !busy && pendingAction == null &&
            uiGate.allowsPrompt(manual)

    private fun canTriggerAutomatically(): Boolean {
        if (mutableVisible.value || !safeToShow(manual = false)) return false
        val entered = foregroundEnteredElapsedMs ?: return false
        if (elapsedRealtimeMs() - entered < foregroundSettleMs) return false
        val current = record ?: return false
        return when (current.status) {
            StarPromptStatus.TRACKING -> current.accumulatedForegroundMs >=
                (triggerThresholdMs - elapsedSinceCheckpoint()).coerceAtLeast(0L)
            StarPromptStatus.SNOOZED -> wallClockMs() >= current.nextPromptAtMs
            StarPromptStatus.STARRED, StarPromptStatus.DISMISSED -> false
        }
    }

    private fun acceptRecord(latest: StarPromptRecord) {
        val current = record
        if (current != null) {
            if (current.status in setOf(StarPromptStatus.STARRED, StarPromptStatus.DISMISSED) &&
                latest.status in setOf(StarPromptStatus.TRACKING, StarPromptStatus.SNOOZED)) return
            if (current.status == StarPromptStatus.SNOOZED && latest.status == StarPromptStatus.TRACKING) return
            if (latest.snoozeCount < current.snoozeCount) return
        }
        record = latest
    }

    private fun revokeIfUnsafe() {
        if (mutableVisible.value && !safeToShow(mutableManual.value)) hide()
    }

    private fun hide() {
        mutableVisible.value = false
        mutableManual.value = false
    }

    private fun changed() {
        changes.value++
    }
}
