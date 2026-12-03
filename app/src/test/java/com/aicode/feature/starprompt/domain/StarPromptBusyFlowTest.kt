package com.aicode.feature.starprompt.domain

import android.app.Application
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.plan.PendingPlanApproval
import com.aicode.feature.agent.domain.tool.plan.PlanApprovalManager
import com.aicode.feature.agent.domain.tool.question.AskUserQuestionManager
import com.aicode.feature.agent.domain.tool.question.PendingUserQuestion
import com.aicode.feature.agent.presentation.AgentUIState
import com.aicode.feature.agent.presentation.QueuedRequest
import com.aicode.feature.agent.presentation.RequestQueueState
import com.aicode.feature.agent.presentation.RunningToolOutput
import com.aicode.feature.agent.presentation.WorkflowStatus
import com.aicode.feature.agent.presentation.runtime.AgentRunManager
import com.aicode.feature.credentials.data.CredentialRequestBridge
import com.aicode.feature.plugin.runtime.PluginApprovalCoordinator
import com.aicode.feature.plugin.runtime.PluginHostApproval
import com.aicode.feature.starprompt.data.StarPromptRecord
import com.aicode.feature.starprompt.data.StarPromptStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class StarPromptBusyFlowTest {
    private class Signals {
        val changes = mutableListOf<Triple<String, () -> Unit, () -> Unit>>()

        fun <T> state(name: String, idle: T, busy: T): MutableStateFlow<T> =
            MutableStateFlow(idle).also { state ->
                changes += Triple(name, { state.value = busy }, { state.value = idle })
            }
    }

    @Test
    fun `every real execution and approval source independently blocks prompts`() = runTest {
        val signals = Signals()
        val manager = mockk<AgentRunManager>()
        val tools = mockk<ToolPermissionManager>()
        val questions = mockk<AskUserQuestionManager>()
        val plans = mockk<PlanApprovalManager>()
        val plugins = mockk<PluginApprovalCoordinator>()
        val credentials = mockk<CredentialRequestBridge>()
        val uiStates = signals.state<Map<String, AgentUIState>>(
            "agentStates", emptyMap(), mapOf("session" to AgentUIState.Loading)
        )
        every { manager.agentStates } returns uiStates
        every { manager.queuedRequests } returns signals.state<Map<String, List<QueuedRequest>>>(
            "queuedRequests", emptyMap(), mapOf("session" to listOf(mockk()))
        )
        every { manager.requestQueueStates } returns signals.state<Map<String, RequestQueueState>>(
            "requestQueueStates", emptyMap(), mapOf("session" to RequestQueueState(0))
        )
        val compacting = signals.state<Map<String, Boolean>>(
            "compactingSessions", emptyMap(), mapOf("session" to true)
        )
        every { manager.compactingSessions } returns compacting
        every { manager.recovering } returns signals.state("recovering", false, true)
        every { manager.recoveryBusySessions } returns signals.state(
            "recoveryBusySessions", emptySet(), setOf("session")
        )
        every { manager.subAgentWaitingSlots } returns signals.state(
            "subAgentWaitingSlots", emptySet(), setOf("session")
        )
        every { manager.approvalSessionIds } returns signals.state(
            "approvalSessionIds", emptySet(), setOf("session")
        )
        every { manager.runningCommandSessions } returns signals.state(
            "runningCommandSessions", emptySet(), setOf("session")
        )
        every { manager.runningTools } returns signals.state<Map<String, Map<String, RunningToolOutput>>>(
            "runningTools", emptyMap(), mapOf("session" to mapOf("tool" to mockk()))
        )
        val preparingTools = MutableStateFlow<Map<String, String>>(emptyMap())
        every { manager.preparingTools } returns preparingTools
        every { tools.pendingRequest } returns signals.state<PendingToolPermission?>(
            "pendingTool", null, mockk()
        )
        every { tools.awaitingSessionIds } returns signals.state(
            "awaitingTool", emptySet(), setOf("session")
        )
        every { questions.pendingQuestion } returns signals.state<PendingUserQuestion?>(
            "pendingQuestion", null, mockk()
        )
        every { plans.pendingPlan } returns signals.state<PendingPlanApproval?>(
            "pendingPlan", null, mockk()
        )
        every { plans.awaitingSessionIds } returns signals.state(
            "awaitingPlan", emptySet(), setOf("session")
        )
        every { plugins.pending } returns signals.state<PluginHostApproval?>(
            "pluginApproval", null, mockk()
        )
        every { credentials.request } returns signals.state<CredentialRequestBridge.CredentialRequest?>(
            "credentialRequest", null, CredentialRequestBridge.CredentialRequest("request", "example.test")
        )
        val busy = StarPromptCoordinator.combineAiBusyFlow(
            manager, tools, questions, plans, plugins, credentials
        ).stateIn(backgroundScope, SharingStarted.Eagerly, true)
        assertTrue(busy.value)
        runCurrent()
        assertFalse(busy.value)
        signals.changes.forEach { (name, activate, deactivate) ->
            activate()
            runCurrent()
            assertTrue(name, busy.value)
            deactivate()
            runCurrent()
            assertFalse(name, busy.value)
        }
        uiStates.value = mapOf("session" to AgentUIState.Streaming)
        runCurrent()
        assertTrue(busy.value)
        uiStates.value = mapOf("session" to AgentUIState.Result(WorkflowStatus.SUCCESS))
        compacting.value = mapOf("session" to false)
        runCurrent()
        assertFalse(busy.value)

        preparingTools.value = mapOf("session" to "tool")
        runCurrent()
        assertFalse(busy.value)
        uiStates.value = mapOf("session" to AgentUIState.Loading)
        runCurrent()
        assertTrue(busy.value)
        val store = mockk<StarPromptStore>()
        every { store.recordFlow } returns MutableStateFlow(StarPromptRecord())
        val coordinator = StarPromptCoordinator(
            store = store,
            aiBusyFlow = busy,
            isForegroundFlow = MutableStateFlow(true),
            scope = backgroundScope,
            elapsedRealtimeMs = { testScheduler.currentTime },
            wallClockMs = { 1_700_000_000_000L }
        )
        coordinator.updateUiGate(
            StarPromptUiGate(
                agreementAccepted = true,
                onboardingActive = false,
                currentRoute = "settings",
                activityResumed = true
            )
        )
        runCurrent()
        coordinator.showManual()
        assertFalse(coordinator.dialogVisible.value)
        uiStates.value = mapOf("session" to AgentUIState.Idle)
        runCurrent()
        assertTrue(preparingTools.value.isNotEmpty())
        assertFalse(busy.value)
        coordinator.showManual()
        assertTrue(coordinator.dialogVisible.value)
        assertTrue(coordinator.isManualPrompt.value)
    }
}
