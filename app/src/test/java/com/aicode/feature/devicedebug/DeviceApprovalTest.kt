package com.aicode.feature.devicedebug

import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.devicedebug.domain.DeviceApproval
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceUserRejected
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceApprovalTest {
    private val grants = mockk<SessionPermissionGrantRepository>(relaxed = true)
    private val permissions = ToolPermissionManager(grants)
    private val approval = DeviceApproval(permissions)
    private val context = AgentContext(null, null, "/project", null, sessionId = "session", recoveryRunId = "run")

    @Test
    fun deviceSessionReviewAcceptsOnceOrSessionWithoutCreatingAGenericGrant() = runTest {
        var previousId: String? = null
        listOf(PermissionChoice.ONCE, PermissionChoice.ALWAYS_SESSION).forEach { choice ->
            val decision = async { approval.confirm(context, "deviceSession", "Review", "Bind target") {} }
            runCurrent()
            val request = requireNotNull(permissions.pendingForSession("session"))
            assertTrue(request.reviewInApp)
            assertTrue(request.allowDeviceSession)
            assertTrue(request.canAllowSession)
            assertNull(request.sessionGrant)
            assertEquals("{}", request.argsPreview)
            assertNotEquals(previousId, request.id)
            previousId = request.id
            permissions.resolve(request.id, choice)
            assertEquals(choice, decision.await())
            assertNull(permissions.pendingRequest.value)
        }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun installAndShizukuReviewRemainOnceOnly() = runTest {
        listOf("deviceInstall", "Shizuku").forEach { toolName ->
            val decision = async { approval.confirm(context, toolName, "Review", "Exact operation") {} }
            runCurrent()
            val request = requireNotNull(permissions.pendingForSession("session"))
            assertTrue(request.reviewInApp)
            assertFalse(request.allowDeviceSession)
            assertFalse(request.canAllowSession)
            assertNull(request.sessionGrant)
            permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
            runCurrent()
            assertFalse(decision.isCompleted)
            assertEquals(request.id, permissions.pendingRequest.value?.id)
            permissions.resolve(request.id, PermissionChoice.ONCE)
            assertEquals(PermissionChoice.ONCE, decision.await())
            assertNull(permissions.pendingRequest.value)
        }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun installAndShizukuRejectUnexpectedSessionApprovalResults() = runTest {
        val unexpected = mockk<ToolPermissionManager>(relaxed = true)
        coEvery { unexpected.awaitApproval(any(), any()) } returns PermissionChoice.ALWAYS_SESSION
        val guarded = DeviceApproval(unexpected)
        listOf("deviceInstall", "Shizuku").forEach { toolName ->
            assertTrue(runCatching { guarded.confirm(context, toolName, "Review", "Operation") {} }.exceptionOrNull() is DeviceUserRejected)
        }
    }

    @Test
    fun rejectionIsTypedAndRemovesThePendingRequest() = runTest {
        val decision = async { runCatching { approval.confirm(context, "deviceInstall", "Install", "APK") {} } }
        runCurrent()
        permissions.resolve(requireNotNull(permissions.pendingRequest.value).id, PermissionChoice.REJECT)
        assertTrue(decision.await().exceptionOrNull() is DeviceUserRejected)
        assertNull(permissions.pendingRequest.value)
        assertTrue(permissions.awaitingSessionIds.value.isEmpty())
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun authorityRevocationWhileWaitingWithdrawsWithoutAUserRejection() = runTest {
        var active = true
        val decision = async {
            runCatching {
                approval.confirm(context, "deviceSession", "Bind", "Target") {
                    if (!active) throw DeviceFailure("DEVICE_SESSION_CHANGED")
                }
            }
        }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        active = false
        advanceTimeBy(151)
        runCurrent()
        assertTrue(decision.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(permissions.pendingById(request.id))
        assertTrue(permissions.awaitingSessionIds.value.isEmpty())
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        assertNull(permissions.pendingById(request.id))
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun sourceCancellationWhileWaitingAlsoWithdrawsInsteadOfHanging() = runTest {
        var active = true
        val decision = async {
            runCatching {
                approval.confirm(context, "deviceSession", "Bind", "Target") {
                    if (!active) throw CancellationException("Source changed")
                }
            }
        }
        runCurrent()
        active = false
        advanceTimeBy(151)
        runCurrent()
        assertTrue(decision.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(permissions.pendingRequest.value)
    }

    @Test
    fun cancellingTheCallerRemovesTheNativeRequestAndOldResponsesCannotApproveReplacement() = runTest {
        val cancelled = async { approval.confirm(context, "deviceSession", "Bind", "Target") {} }
        runCurrent()
        val old = requireNotNull(permissions.pendingRequest.value)
        cancelled.cancelAndJoin()
        assertNull(permissions.pendingRequest.value)
        val replacement = async { approval.confirm(context, "deviceSession", "Bind", "Target") {} }
        runCurrent()
        val fresh = requireNotNull(permissions.pendingRequest.value)
        permissions.resolve(old.id, PermissionChoice.ALWAYS_SESSION)
        runCurrent()
        assertFalse(replacement.isCompleted)
        assertNotEquals(old.id, fresh.id)
        permissions.resolve(fresh.id, PermissionChoice.ONCE)
        assertEquals(PermissionChoice.ONCE, replacement.await())
        assertNull(permissions.pendingRequest.value)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun approvalRechecksAuthorityBeforeReturning() = runTest {
        var active = true
        val decision = async {
            runCatching {
                approval.confirm(context, "deviceInstall", "Install", "APK") {
                    if (!active) throw DeviceFailure("DEVICE_SESSION_CHANGED")
                }
            }
        }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        active = false
        permissions.resolve(request.id, PermissionChoice.ONCE)
        assertEquals("DEVICE_SESSION_CHANGED", (decision.await().exceptionOrNull() as DeviceFailure).code)
        assertNull(permissions.pendingRequest.value)
    }

    @Test
    fun missingSessionCannotCreateAnApproval() = runTest {
        val failure = runCatching { approval.confirm(context.copy(sessionId = null), "deviceSession", "Bind", "Target") {} }
        assertEquals("DEVICE_SESSION_REQUIRED", (failure.exceptionOrNull() as DeviceFailure).code)
        assertNull(permissions.pendingRequest.value)
    }
}
