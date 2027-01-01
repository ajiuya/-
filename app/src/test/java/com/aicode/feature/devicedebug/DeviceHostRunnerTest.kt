package com.aicode.feature.devicedebug

import android.content.Context
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.permission.PermissionDecision
import com.aicode.feature.agent.domain.permission.PermissionRule
import com.aicode.feature.agent.domain.permission.PermissionRulesRepository
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.PermissionNamespace
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.PermissionSource
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict
import com.aicode.feature.agent.domain.shizuku.ShizukuCommandResult
import com.aicode.feature.agent.domain.shizuku.ShizukuIdentity
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.devicedebug.domain.DeviceApproval
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceHostRunner
import com.aicode.feature.devicedebug.domain.DeviceUserRejected
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceHostRunnerTest {
    private val grants = mockk<SessionPermissionGrantRepository>(relaxed = true)
    private val permissions = ToolPermissionManager(grants)
    private val policy = mockk<ToolPermissionPolicyEngine>()
    private val shizuku = mockk<ShizukuManager>()
    private val app = mockk<Context>()
    private val context = AgentContext(null, null, "/project", null, sessionId = "session")
    private val runner = DeviceHostRunner(policy, shizuku, DeviceApproval(permissions), app)
    private var identity: ShizukuIdentity? = ShizukuIdentity(2000, "connection")
    private val issued = mutableListOf<String>()
    private val consumed = mutableListOf<String>()
    private val revoked = mutableListOf<String>()
    private val livePermits = mutableSetOf<String>()
    private val logcat = "/system/bin/logcat -d -b main -b crash --uid=12345 -v epoch,uid -t 1000"
    private val meminfo = "/system/bin/dumpsys meminfo com.example.debug"
    private val gfxinfo = "/system/bin/dumpsys gfxinfo com.example.debug framestats"

    private fun evaluation(verdict: Verdict = Verdict.ALLOW) = EvalResult(
        verdict, shizukuIdentity = identity,
        permissionSource = PermissionSource(PermissionNamespace.HOST, workspaceSelectionId = "selection"),
    )

    @Before
    fun prepare() {
        every { app.getString(any()) } answers { "resource:${firstArg<Int>()}" }
        every { app.getString(any(), *anyVararg()) } answers { "resource:${firstArg<Int>()}" }
        coEvery { policy.evaluate("Shizuku", any(), "session", any()) } answers { evaluation() }
        every { shizuku.accessSnapshot() } answers { identity }
        every { shizuku.authorize("session", any(), any()) } answers {
            if (identity != thirdArg<ShizukuIdentity>()) null else {
                val permit = "permit-${issued.size + 1}"
                issued += permit
                livePermits += permit
                permit
            }
        }
        every { shizuku.revokePermit(any()) } answers {
            revoked += firstArg<String>()
            livePermits.remove(firstArg<String>())
            Unit
        }
        coEvery { shizuku.runApprovedCommand(any(), any(), "session", any()) } answers {
            assertEquals(10_000L, secondArg<Long>())
            val permit = arg<String>(3)
            assertTrue(livePermits.remove(permit))
            consumed += permit
            ShizukuCommandResult("diagnostic output", 0)
        }
    }

    @Test
    fun exactFixedCommandsUseFreshSingleUsePermitsAndNeverTheUnsafeEntryPoint() = runTest {
        for (command in listOf(logcat, meminfo, gfxinfo, logcat)) {
            assertEquals("diagnostic output", runner.run(command, context) {})
        }
        for (command in listOf(logcat, meminfo, gfxinfo)) {
            coVerify(exactly = if (command == logcat) 4 else 2) {
                policy.evaluate("Shizuku", mapOf("command" to JsonPrimitive(command), "timeout" to JsonPrimitive(10L)), "session", null)
            }
        }
        assertEquals(4, issued.toSet().size)
        assertEquals(issued, consumed)
        assertEquals(issued, revoked)
        assertTrue(livePermits.isEmpty())
        assertNull(permissions.pendingRequest.value)
        coVerify(exactly = 0) { shizuku.runCommand(any(), any()) }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun originalShizukuWholeToolAndCommandDenialsCannotBeBypassed() = runTest {
        val rules = mockk<PermissionRulesRepository>()
        val realPolicy = ToolPermissionPolicyEngine(rules, grants, app, mockk(), shizuku)
        val restricted = DeviceHostRunner(realPolicy, shizuku, DeviceApproval(permissions), app)
        for (pattern in listOf(PermissionRule.WHOLE_TOOL, "/system/bin/logcat")) {
            coEvery { rules.loadEffectiveForCurrentProject() } returns listOf(PermissionRule("Shizuku", pattern, PermissionDecision.DENY))
            val failure = runCatching { restricted.run(logcat, context) {} }.exceptionOrNull()
            assertEquals("SYSTEM_DENIED", (failure as DeviceFailure).code)
        }
        assertTrue(issued.isEmpty())
        coVerify(exactly = 0) { shizuku.runApprovedCommand(any(), any(), any(), any()) }
    }

    @Test
    fun missingUnsupportedOrUnreadyNativeIdentityCannotIssueAPermit() = runTest {
        for (unavailable in listOf(null, ShizukuIdentity(-1, "unknown"), ShizukuIdentity(1000, "system"), ShizukuIdentity(0, ""))) {
            identity = unavailable
            val failure = runCatching { runner.run(logcat, context) {} }.exceptionOrNull()
            assertEquals("SHIZUKU_NOT_READY", (failure as DeviceFailure).code)
        }
        coEvery { policy.evaluate("Shizuku", any(), any(), any()) } returns EvalResult(Verdict.DENY, channelUnavailable = true)
        val failure = runCatching { runner.run(logcat, context) {} }.exceptionOrNull()
        assertEquals("SHIZUKU_NOT_READY", (failure as DeviceFailure).code)
        assertTrue(issued.isEmpty())
    }

    @Test
    fun hostProofNeverSubstitutesTheGuestProfileForTheNativeSource() = runTest {
        for (namespace in PermissionNamespace.entries.filter { it != PermissionNamespace.HOST }) {
            coEvery { policy.evaluate("Shizuku", any(), any(), any()) } returns
                evaluation().copy(permissionSource = PermissionSource(namespace))
            assertTrue(runCatching { runner.run(meminfo, context) {} }.exceptionOrNull() is ExecutionSourceChangedException)
        }
        coEvery { policy.evaluate("Shizuku", any(), any(), any()) } answers { evaluation() }
        val execution = WorkspaceExecutionContext(ExecutionMode.LOCAL_PROOT, "guest-profile", mockk(), null, null) {}
        withContext(execution) { assertEquals("diagnostic output", runner.run(meminfo, context) {}) }
        coVerify(exactly = 2) { policy.evaluate("Shizuku", any(), "session", execution) }
        assertEquals(1, consumed.size)
    }

    @Test
    fun askIsIndependentNativeOnceReviewWithoutSavingOrReusingBroadGrant() = runTest {
        val reviewed = evaluation(Verdict.ASK).copy(
            askTitle = "Policy title", approvalNote = "Policy details", sessionGrant = "host-write-session-v1:test",
            hostSystemUncertainties = setOf("unknown command"),
        )
        coEvery { policy.evaluate("Shizuku", any(), any(), any()) } returns reviewed
        repeat(2) {
            val decision = async { runner.run(logcat, context) {} }
            runCurrent()
            val request = requireNotNull(permissions.pendingRequest.value)
            assertTrue(request.reviewInApp)
            assertNull(request.sessionGrant)
            assertFalse(request.canAllowSession)
            assertEquals("Policy title", request.title)
            assertTrue(request.details.contains("Policy details"))
            assertTrue(request.details.contains(logcat))
            assertEquals(it, issued.size)
            permissions.resolve(request.id, PermissionChoice.ONCE)
            assertEquals("diagnostic output", decision.await())
        }
        assertEquals(2, consumed.toSet().size)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun anExistingBroadAllowWithUncertainEvidenceStillRequiresANewOnceReview() = runTest {
        coEvery { policy.evaluate("Shizuku", any(), any(), any()) } returns
            evaluation().copy(hostSystemUncertainties = setOf("unknown command"))
        val decision = async { runner.run(logcat, context) {} }
        runCurrent()
        assertTrue(issued.isEmpty())
        val request = requireNotNull(permissions.pendingRequest.value)
        assertNull(request.sessionGrant)
        permissions.resolve(request.id, PermissionChoice.ONCE)
        assertEquals("diagnostic output", decision.await())
        assertEquals(1, consumed.size)
    }

    @Test
    fun connectionLossOrDeviceRevocationWhileWaitingWithdrawsReviewWithoutExecution() = runTest {
        val reviewed = evaluation(Verdict.ASK)
        coEvery { policy.evaluate("Shizuku", any(), any(), any()) } returns reviewed
        for (nativeRevocation in listOf(true, false)) {
            identity = reviewed.shizukuIdentity
            var active = true
            val decision = async {
                runCatching { runner.run(logcat, context) { if (!active) throw DeviceFailure("DEVICE_SESSION_CHANGED") } }
            }
            runCurrent()
            assertTrue(permissions.pendingRequest.value != null)
            if (nativeRevocation) identity = null else active = false
            advanceTimeBy(151)
            runCurrent()
            assertTrue(decision.await().exceptionOrNull() is ExecutionSourceChangedException)
            assertNull(permissions.pendingRequest.value)
        }
        assertTrue(issued.isEmpty())
        coVerify(exactly = 0) { shizuku.runApprovedCommand(any(), any(), any(), any()) }
    }

    @Test
    fun policyDenyOrProofChangeAfterReviewCannotExecuteOrRemintAPermit() = runTest {
        val reviewed = evaluation(Verdict.ASK)
        val changes = listOf(
            reviewed.copy(verdict = Verdict.DENY),
            reviewed.copy(permissionSource = PermissionSource(PermissionNamespace.HOST, workspaceSelectionId = "replacement")),
            reviewed.copy(shizukuIdentity = ShizukuIdentity(0, "replacement")),
            reviewed.copy(hostSystemTargets = setOf("READ:/system/build.prop")),
            reviewed.copy(hostSystemUncertainties = setOf("new uncertainty")),
            reviewed.copy(rootGeneration = 99, rootAuthorityId = "other channel"),
            reviewed.copy(hostWriteRootGeneration = 99, hostWriteRootAuthorityId = "guest channel"),
        )
        for (changed in changes) {
            var evaluationCount = 0
            coEvery { policy.evaluate("Shizuku", any(), any(), any()) } answers {
                if (evaluationCount++ == 0) reviewed else changed
            }
            val decision = async { runCatching { runner.run(logcat, context) {} } }
            runCurrent()
            permissions.resolve(requireNotNull(permissions.pendingRequest.value).id, PermissionChoice.ONCE)
            val failure = decision.await().exceptionOrNull()
            if (changed.verdict == Verdict.DENY) assertEquals("SYSTEM_DENIED", (failure as DeviceFailure).code)
            else assertTrue(failure is ExecutionSourceChangedException)
            assertEquals(2, evaluationCount)
        }
        assertTrue(issued.isEmpty())
    }

    @Test
    fun identityChangeImmediatelyAfterMintingRevokesTheUnusedPermit() = runTest {
        every { shizuku.authorize(any(), any(), any()) } answers {
            identity = ShizukuIdentity(0, "new-connection")
            issued += "unused"
            livePermits += "unused"
            "unused"
        }
        assertTrue(runCatching { runner.run(meminfo, context) {} }.exceptionOrNull() is ExecutionSourceChangedException)
        assertEquals(listOf("unused"), revoked)
        assertTrue(livePermits.isEmpty())
        assertTrue(consumed.isEmpty())
    }

    @Test
    fun nativeFailureHasNoRawOutputAndIsNeverRetried() = runTest {
        coEvery { shizuku.runApprovedCommand(any(), any(), any(), any()) } returns ShizukuCommandResult("private raw output", 1)
        val failure = runCatching { runner.run(meminfo, context) {} }.exceptionOrNull()
        assertEquals("SHIZUKU_COMMAND_FAILED", (failure as DeviceFailure).code)
        assertFalse(failure.message.orEmpty().contains("private raw output"))
        coVerify(exactly = 1) { shizuku.runApprovedCommand(any(), any(), any(), any()) }
        assertEquals(issued, revoked)
        assertTrue(livePermits.isEmpty())
    }

    @Test
    fun cancellationReclaimsThePermitWithoutRetry() = runTest {
        val entered = CompletableDeferred<Unit>()
        coEvery { shizuku.runApprovedCommand(any(), any(), any(), any()) } coAnswers {
            entered.complete(Unit)
            awaitCancellation()
        }
        val decision = async { runner.run(gfxinfo, context) {} }
        entered.await()
        decision.cancelAndJoin()
        assertEquals(issued, revoked)
        assertTrue(livePermits.isEmpty())
        coVerify(exactly = 1) { shizuku.runApprovedCommand(any(), any(), any(), any()) }
    }

    @Test
    fun userRejectionEscapesWithoutIssuingAnyPermit() = runTest {
        coEvery { policy.evaluate("Shizuku", any(), any(), any()) } returns evaluation(Verdict.ASK)
        val decision = async { runCatching { runner.run(logcat, context) {} } }
        runCurrent()
        permissions.resolve(requireNotNull(permissions.pendingRequest.value).id, PermissionChoice.REJECT)
        assertTrue(decision.await().exceptionOrNull() is DeviceUserRejected)
        assertTrue(issued.isEmpty())
        assertNull(permissions.pendingRequest.value)
    }

    @Test
    fun timeoutIsBoundToTenSecondsAndRevokesWithoutRetry() = runTest {
        coEvery { shizuku.runApprovedCommand(any(), any(), any(), any()) } coAnswers { awaitCancellation() }
        val decision = async { runCatching { runner.run(gfxinfo, context) {} } }
        runCurrent()
        advanceTimeBy(10_001)
        runCurrent()
        assertEquals("SHIZUKU_COMMAND_TIMEOUT", (decision.await().exceptionOrNull() as DeviceFailure).code)
        assertEquals(issued, revoked)
        assertTrue(livePermits.isEmpty())
        coVerify(exactly = 1) { shizuku.runApprovedCommand(gfxinfo, 10_000L, "session", any()) }
    }

    @Test
    fun allowCannotTurnIntoUnreviewedAskBeforeMintingAPermit() = runTest {
        var count = 0
        coEvery { policy.evaluate("Shizuku", any(), any(), any()) } answers {
            evaluation(if (count++ == 0) Verdict.ALLOW else Verdict.ASK)
        }
        assertTrue(runCatching { runner.run(meminfo, context) {} }.exceptionOrNull() is ExecutionSourceChangedException)
        assertTrue(issued.isEmpty())
        assertNull(permissions.pendingRequest.value)
    }

    @Test
    fun rootShizukuUsesItsRealIdentityRatherThanAssumingShell() = runTest {
        identity = ShizukuIdentity(0, "root-connection")
        runner.run(meminfo, context) {}
        verify(exactly = 1) { shizuku.authorize("session", meminfo, ShizukuIdentity(0, "root-connection")) }
        assertEquals(issued, consumed)
        assertEquals(issued, revoked)
    }

    @Test
    fun nonWhitelistedGrammarAndUnsafeShellSyntaxAreRejectedBeforePolicyOrNativeAccess() = runTest {
        val invalid = listOf(
            "logcat -d", logcat + "\n", logcat + "; id", logcat.replace("1000", "1001"),
            logcat.replace("12345", "9999"), logcat.replace("12345", "012345"), logcat.replace("12345", "2147483648"),
            logcat.replace("epoch,uid", "threadtime"), logcat.replace("-t 1000", "-T 1"),
            "/system/bin/dumpsys meminfo", "$meminfo --checkin", "$gfxinfo reset", "$meminfo | id",
            "/system/bin/dumpsys meminfo single", "/system/bin/dumpsys meminfo com.example.\$(id)",
            "/system/bin/dumpsys meminfo com.example-name", "/system/bin/dumpsys meminfo 0com.example",
            "/system/bin/dumpsys meminfo " + "a.".repeat(31) + "a",
            "/system/bin/dumpsys meminfo com." + "a".repeat(252),
        )
        for (command in invalid) {
            val failure = runCatching { runner.run(command, context) {} }.exceptionOrNull()
            assertEquals(command, "DEVICE_HOST_COMMAND_NOT_ALLOWED", (failure as DeviceFailure).code)
        }
        coVerify(exactly = 0) { policy.evaluate(any(), any(), any(), any()) }
        verify(exactly = 0) { shizuku.accessSnapshot() }
        assertTrue(issued.isEmpty())
    }
}
