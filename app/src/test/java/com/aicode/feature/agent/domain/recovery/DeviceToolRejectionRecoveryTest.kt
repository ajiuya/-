package com.aicode.feature.agent.domain.recovery

import com.aicode.feature.agent.data.local.dao.RecoveryDaoFixture
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.toTransportString
import com.aicode.feature.devicedebug.domain.DeviceToolsCatalog
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceToolRejectionRecoveryTest {
    private data class Active(
        val ledger: RecoveryDaoFixture,
        val repository: RecoveryRepository,
        val request: RecoveryRequest,
        val run: RecoveryRun,
        val step: RecoveryStep,
        val call: ToolCall,
    )

    private suspend fun active(name: String = "deviceInstall", started: Boolean = true): Active {
        val ledger = RecoveryDaoFixture()
        val repository = RecoveryRepository(ledger.dao)
        val request = repository.enqueue("session", RecoveryRequestPayload("test", "/project"), "local")
        val run = requireNotNull(repository.claim(request.id, "local"))
        val step = requireNotNull(repository.beginStep(run.id))
        val call = ToolCall("real-call-id", name, emptyMap())
        assertTrue(repository.commitAssistant(run.id, step, AgentMessageEntity(
            "assistant", "session", "ASSISTANT", "proposal", 1, toolCallsJson = Json.encodeToString(listOf(call))
        )))
        assertTrue(repository.markToolWaitingApproval(run.id, call.id))
        if (started) assertTrue(repository.markToolStarted(run.id, call.id))
        return Active(ledger, repository, request, run, step, call)
    }

    @Test
    fun deviceRejectionBindsTheRealCommittedCallWithoutResettingStartedStatus() = runTest {
        for (name in DeviceToolsCatalog.names) {
            val active = active(name)
            with(active) {
                repository.recordDeviceToolRejection(run.id, call.id)
                val proof = requireNotNull(repository.run(run.id)?.resumeSnapshot)
                assertEquals(call.id, proof.rejectedToolCallId)
                assertEquals(run.id, proof.sourceRunId)
                assertEquals(step.step, proof.sourceStep)
                assertEquals(step.revision, proof.sourceRevision)
                assertEquals(RecoveryStage.TOOLS_UNKNOWN, proof.stage)
                assertEquals("STARTED", ledger.tools.getValue(run.id to call.id).status)
                assertNull(repository.beginStep(run.id))
            }
        }
    }

    @Test
    fun finishedDeviceRejectionCannotBeResumedAsAnotherModelStepOrReclaimedAfterFailure() = runTest {
        with(active()) {
            repository.recordDeviceToolRejection(run.id, call.id)
            assertTrue(repository.commitToolResult(run.id, AgentMessageEntity(
                "tool_${call.id}", "session", "TOOL", ToolResult.Error("Rejected", "USER_REJECTED").toTransportString(), 2,
                toolCallId = call.id, toolName = call.name, isError = true
            )))
            assertNull(repository.beginStep(run.id))
            assertTrue(repository.finish(run.id, RecoveryStatus.FAILED))
            assertEquals(RecoveryStatus.ABANDONED, repository.request(request.id)?.status)
            assertNull(repository.claim(request.id, "local", confirmed = true))
        }
    }

    @Test
    fun randomRequestIdsAndCallsOutsideTheDeviceCatalogCannotCreateADeviceRejection() = runTest {
        with(active()) {
            val writes = ledger.writes.toList()
            repository.recordDeviceToolRejection(run.id, "native-request-uuid")
            repository.recordDeviceToolRejection("another-run", call.id)
            assertEquals(writes, ledger.writes)
            assertNull(repository.run(run.id)?.resumeSnapshot?.rejectedToolCallId)
        }
        for (name in listOf("Shizuku", "Root", "writeFile", "submitPlan", "deviceInstallSpoof")) {
            with(active(name)) {
                val writes = ledger.writes.toList()
                repository.recordDeviceToolRejection(run.id, call.id)
                assertEquals(writes, ledger.writes)
                assertNull(repository.run(run.id)?.resumeSnapshot?.rejectedToolCallId)
            }
        }
    }

    @Test
    fun genericApprovalRejectionStillCannotTreatStartedDeviceToolsAsUnexecuted() = runTest {
        with(active()) {
            val writes = ledger.writes.toList()
            repository.recordRejection(run.id, call.id, plan = false)
            assertEquals(writes, ledger.writes)
            assertNull(repository.run(run.id)?.resumeSnapshot?.rejectedToolCallId)
            assertEquals("STARTED", ledger.tools.getValue(run.id to call.id).status)
        }
    }

    @Test
    fun deviceRejectionRequiresStartedStatusAndCurrentStepRevisionAndHistoryIdentity() = runTest {
        val mutations: List<(Active) -> Unit> = listOf(
            { active -> active.ledger.tools[active.run.id to active.call.id] = active.ledger.tools.getValue(active.run.id to active.call.id).copy(status = "WAITING_APPROVAL") },
            { active -> active.ledger.tools[active.run.id to active.call.id] = active.ledger.tools.getValue(active.run.id to active.call.id).copy(status = "FINISHED") },
            { active -> active.ledger.tools[active.run.id to active.call.id] = active.ledger.tools.getValue(active.run.id to active.call.id).copy(revision = 99) },
            { active -> active.ledger.tools[active.run.id to active.call.id] = active.ledger.tools.getValue(active.run.id to active.call.id).copy(step = 99) },
            { active -> active.ledger.messages["assistant"] = active.ledger.messages.getValue("assistant").copy(sessionId = "another-session") },
            { active -> active.ledger.messages["assistant"] = active.ledger.messages.getValue("assistant").copy(role = "USER") },
            { active -> active.ledger.messages["assistant"] = active.ledger.messages.getValue("assistant").copy(toolCallsJson = "invalid") },
            { active -> active.ledger.messages["assistant"] = active.ledger.messages.getValue("assistant").copy(toolCallsJson = Json.encodeToString(listOf(active.call.copy(name = "Shizuku")))) },
            { active -> active.ledger.messages.remove("assistant"); Unit },
        )
        for (mutate in mutations) {
            val active = active()
            mutate(active)
            with(active) {
                val writes = ledger.writes.toList()
                repository.recordDeviceToolRejection(run.id, call.id)
                assertEquals(writes, ledger.writes)
                assertNull(repository.run(run.id)?.resumeSnapshot?.rejectedToolCallId)
            }
        }
    }

    @Test
    fun staleOwnerAndFinishedRunsCannotAddARejectionProof() = runTest {
        with(active()) {
            ledger.runs[run.id] = ledger.runs.getValue(run.id).copy(ownerFence = "other-owner")
            val writes = ledger.writes.toList()
            repository.recordDeviceToolRejection(run.id, call.id)
            assertEquals(writes, ledger.writes)
            assertNull(repository.run(run.id)?.resumeSnapshot?.rejectedToolCallId)
            assertFalse(repository.isCurrent(run.id))
        }
        with(active()) {
            assertTrue(repository.finish(run.id, RecoveryStatus.FAILED))
            val writes = ledger.writes.toList()
            repository.recordDeviceToolRejection(run.id, call.id)
            assertEquals(writes, ledger.writes)
            assertNull(repository.run(run.id)?.resumeSnapshot?.rejectedToolCallId)
        }
    }
}
