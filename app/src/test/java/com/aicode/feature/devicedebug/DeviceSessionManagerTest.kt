package com.aicode.feature.devicedebug

import android.content.Context
import com.aicode.feature.agent.domain.container.ExecutionBackend
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.shizuku.ShizukuIdentity
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.devicedebug.data.DeviceUiBridge
import com.aicode.feature.devicedebug.domain.DeviceApproval
import com.aicode.feature.devicedebug.domain.DeviceCapturedImage
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceLease
import com.aicode.feature.devicedebug.domain.DevicePackages
import com.aicode.feature.devicedebug.domain.DeviceSessionManager
import com.aicode.feature.devicedebug.domain.DeviceTarget
import com.aicode.feature.devicedebug.domain.DeviceUserRejected
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceSessionManagerTest {
    private val app = mockk<Context>()
    private val workspaces = mockk<WorkspaceRepository>()
    private val packages = mockk<DevicePackages>()
    private val bridge = mockk<DeviceUiBridge>()
    private val grants = mockk<SessionPermissionGrantRepository>(relaxed = true)
    private val permissions = ToolPermissionManager(grants)
    private val shizuku = mockk<ShizukuManager>()
    private val shizukuIdentity = MutableStateFlow<ShizukuIdentity?>(ShizukuIdentity(2000, "connection-a"))
    private var shizukuGeneration = 0L
    private val ref = WorkspaceRef.nativeLocal("profile", "/work/project")
    private val selected = MutableStateFlow(WorkspaceRepository.Selection(Workspace("project", "/work/project", ref = ref)))
    private val context = AgentContext(null, null, "/work/project", null, sessionId = "owner", recoveryRunId = "run")
    private var target = DeviceTarget("com.example.debug", 12001, 42, setOf("signer-a"))
    private var connected = true
    private var generation = 7L
    private var sourceCurrent = true
    private lateinit var execution: WorkspaceExecutionContext
    private lateinit var manager: DeviceSessionManager

    @Before
    fun setUp() {
        every { app.getString(any<Int>()) } returns "Review device session"
        every { app.getString(any<Int>(), *anyVararg()) } returns "Review test target identity"
        every { workspaces.selection } returns selected
        every { workspaces.currentWorkspaceRef() } answers { selected.value.workspace?.ref }
        every { packages.target(any()) } answers { target }
        every { bridge.connected } answers { connected }
        every { bridge.generation } answers { generation }
        every { bridge.activate(any(), any()) } answers {
            if (secondArg<Long>() != generation) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
            ++generation
        }
        every { bridge.clear() } answers { generation++; Unit }
        every { shizuku.identity } returns shizukuIdentity
        every { shizuku.identityGeneration } answers { shizukuGeneration }
        every { shizuku.refreshState() } returns Unit
        execution = execution()
        manager = DeviceSessionManager(app, workspaces, packages, bridge, DeviceApproval(permissions), shizuku)
    }

    @After
    fun tearDown() {
        manager.stopAll()
    }

    @Test
    fun bindCannotActivateOrPublishATargetBeforeFreshNativeConfirmation() = runTest {
        val binding = async { manager.bind(target.packageName, context, execution) }
        runCurrent()
        val request = requireNotNull(permissions.pendingForSession("owner"))
        assertEquals("deviceSession", request.toolName)
        assertTrue(request.reviewInApp)
        assertTrue(request.allowDeviceSession)
        assertTrue(request.canAllowSession)
        assertNull(request.sessionGrant)
        assertNull(manager.activePackage.value)
        verify(exactly = 0) { bridge.activate(any(), any()) }
        permissions.resolve(request.id, PermissionChoice.ONCE)
        val lease = binding.await()
        assertFalse(lease.allowSession)
        assertEquals(target.packageName, manager.activePackage.value)
        assertSame(lease, manager.current(context, execution))
        verify(exactly = 1) { bridge.activate(target, any()) }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun onceApprovalNeverAllowsARepeatedBindWithoutFreshConfirmation() = runTest {
        val first = bindApproved()
        val binding = async { manager.bind(target.packageName, context, execution) }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        assertFalse(binding.isCompleted)
        assertFalse(first.allowSession)
        assertSame(first, manager.current(context, execution))
        verify(exactly = 1) { bridge.activate(any(), any()) }
        permissions.resolve(request.id, PermissionChoice.ONCE)
        val second = binding.await()
        assertFalse(second.allowSession)
        assertNotEquals(first.id, second.id)
        verify(exactly = 2) { bridge.activate(any(), any()) }
    }

    @Test
    fun sessionApprovalReusesOnlyTheSameActiveLeaseWithoutChangingGenerationOrImages() = runTest {
        val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(first, image(first.serviceGeneration))
        val before = generation
        repeat(2) {
            val rebound = async { manager.bind(target.packageName, context, execution) }
            runCurrent()
            assertTrue(rebound.isCompleted)
            assertSame(first, rebound.await())
            assertSame(first, manager.current(context, execution))
            assertNull(permissions.pendingRequest.value)
            assertEquals(before, generation)
            assertTrue(first.screenshots.containsKey(id))
        }
        verify(exactly = 1) { bridge.activate(any(), any()) }
        verify(exactly = 3) { shizuku.refreshState() }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun sessionApprovalCannotBeUsedByAnotherChat() = runTest {
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        failure("DEVICE_BUSY") { manager.bind(target.packageName, context.copy(sessionId = "other-owner"), execution) }
        assertNull(permissions.pendingRequest.value)
        assertSame(lease, manager.current(context, execution))
        manager.stop(context)
        val other = context.copy(sessionId = "other-owner")
        val replacement = bindApproved(agent = other)
        assertEquals("other-owner", replacement.owner)
        assertFalse(replacement.allowSession)
        assertNotEquals(lease.id, replacement.id)
    }

    @Test
    fun sessionApprovalDoesNotSurviveAnyTargetIdentityChangeOrAChangeBack() = runTest {
        val initial = target
        val changes = listOf(
            initial.copy(packageName = "com.example.other"),
            initial.copy(uid = initial.uid + 1),
            initial.copy(versionCode = initial.versionCode + 1),
            initial.copy(signers = setOf("signer-b")),
        )
        changes.forEach { replacement ->
            target = initial
            val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
            val id = manager.screenshot(first, image(first.serviceGeneration))
            target = replacement
            val second = bindApproved()
            assertNotEquals(first.id, second.id)
            assertFalse(second.allowSession)
            assertTrue(first.screenshots.isEmpty())
            failure("DEVICE_SESSION_EXPIRED") { manager.images(first, id, id) }
            target = initial
            val restored = bindApproved()
            assertNotEquals(first.id, restored.id)
            assertFalse(restored.allowSession)
        }
    }

    @Test
    fun sessionApprovalDoesNotSurviveADelegationSourceChangeOrAChangeBack() = runTest {
        val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val other = execution(identity = "delegation-b")
        val replacement = bindApproved(source = other)
        assertEquals("delegation-b", replacement.sourceIdentity)
        assertFalse(replacement.allowSession)
        assertNotEquals(first.id, replacement.id)
        val restored = bindApproved()
        assertFalse(restored.allowSession)
        assertNotEquals(first.id, restored.id)
    }

    @Test
    fun sessionApprovalDoesNotSurviveANewSelectionObjectForTheSameWorkspace() = runTest {
        val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
        selected.value = WorkspaceRepository.Selection(selected.value.workspace)
        val replacement = bindApproved()
        assertNotEquals(first.id, replacement.id)
        assertSame(selected.value, replacement.selection)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun sessionApprovalDoesNotSurviveShizukuUidConnectionLossOrAppearance() = runTest {
        val original = ShizukuIdentity(2000, "connection-a")
        val changes = listOf(
            original to ShizukuIdentity(2000, "connection-b"),
            original to ShizukuIdentity(0, "connection-a"),
            original to null,
            null to original,
        )
        changes.forEach { (before, after) ->
            shizukuIdentity.value = before
            val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
            shizukuIdentity.value = after
            val replacement = bindApproved()
            assertNotEquals(first.id, replacement.id)
            assertEquals(after, replacement.shizukuIdentity)
            assertFalse(replacement.allowSession)
        }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun stableUnavailableShizukuRefreshesKeepTheSameSessionApproval() = runTest {
        shizukuIdentity.value = null
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        val before = generation
        repeat(3) {
            val rebound = async { manager.bind(target.packageName, context, execution) }
            runCurrent()
            assertTrue(rebound.isCompleted)
            assertSame(lease, rebound.await())
            assertNull(shizukuIdentity.value)
            assertNull(permissions.pendingRequest.value)
            assertEquals(0L, lease.shizukuGeneration)
            assertEquals(before, generation)
            assertTrue(lease.screenshots.containsKey(id))
        }
        verify(exactly = 4) { shizuku.refreshState() }
        verify(exactly = 1) { bridge.activate(any(), any()) }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun unobservedNullIdentityRoundTripRequiresFreshBindingAndDiscardsOldImages() = runTest {
        shizukuIdentity.value = null
        shizukuGeneration = 12L
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        shizukuRoundTrip()
        assertNull(shizukuIdentity.value)
        val replacement = bindApproved()
        assertNotEquals(lease.id, replacement.id)
        assertEquals(12L, lease.shizukuGeneration)
        assertEquals(14L, replacement.shizukuGeneration)
        assertFalse(replacement.allowSession)
        assertTrue(lease.screenshots.isEmpty())
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, id, id) }
        assertSame(replacement, manager.current(context, execution))
    }

    @Test
    fun currentRevokesSessionApprovalAfterAnUnobservedNullIdentityRoundTrip() = runTest {
        shizukuIdentity.value = null
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        shizukuRoundTrip()
        failure("DEVICE_SESSION_EXPIRED") { manager.current(context, execution) }
        assertNull(manager.activePackage.value)
        assertTrue(lease.screenshots.isEmpty())
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, id, id) }
        failure("DEVICE_SESSION_REQUIRED") { manager.current(context, execution) }
        val replacement = bindApproved()
        assertNotEquals(lease.id, replacement.id)
        assertEquals(shizukuGeneration, replacement.shizukuGeneration)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun refreshIdentityRoundTripRevokesSessionReuseEvenWhenTheIdentityRemainsNull() = runTest {
        shizukuIdentity.value = null
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        every { shizuku.refreshState() } answers { shizukuRoundTrip() }
        assertTrue(runCatching { manager.bind(target.packageName, context, execution) }.exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(shizukuIdentity.value)
        assertNull(manager.activePackage.value)
        assertNull(permissions.pendingRequest.value)
        assertTrue(lease.screenshots.isEmpty())
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, id, id) }
        verify(exactly = 1) { bridge.activate(any(), any()) }
        every { shizuku.refreshState() } returns Unit
        val replacement = bindApproved()
        assertNotEquals(lease.id, replacement.id)
        assertEquals(shizukuGeneration, replacement.shizukuGeneration)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun identityRoundTripWhileWaitingWithdrawsApprovalAndLateSessionAllowanceCannotBind() = runTest {
        shizukuIdentity.value = null
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        shizukuRoundTrip()
        advanceTimeBy(151)
        runCurrent()
        assertTrue(binding.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(permissions.pendingRequest.value)
        assertNull(manager.activePackage.value)
        verify(exactly = 0) { bridge.activate(any(), any()) }
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        val replacement = bindApproved()
        assertEquals(shizukuGeneration, replacement.shizukuGeneration)
        assertFalse(replacement.allowSession)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun refreshIdentityRoundTripCannotCommitAnAlreadyApprovedSessionAllowance() = runTest {
        shizukuIdentity.value = null
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        every { shizuku.refreshState() } answers { shizukuRoundTrip() }
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        assertTrue(binding.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(shizukuIdentity.value)
        assertNull(manager.activePackage.value)
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 0) { bridge.activate(any(), any()) }
        every { shizuku.refreshState() } returns Unit
        val replacement = bindApproved()
        assertEquals(shizukuGeneration, replacement.shizukuGeneration)
        assertFalse(replacement.allowSession)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun activationIdentityRoundTripCannotCommitSessionAllowance() = runTest {
        shizukuIdentity.value = null
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        every { bridge.activate(any(), any()) } answers {
            if (secondArg<Long>() != generation) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
            shizukuRoundTrip()
            ++generation
        }
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        assertTrue(binding.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(shizukuIdentity.value)
        assertNull(manager.activePackage.value)
        assertNull(permissions.pendingRequest.value)
        every { bridge.activate(any(), any()) } answers {
            if (secondArg<Long>() != generation) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
            ++generation
        }
        val replacement = bindApproved()
        assertEquals(shizukuGeneration, replacement.shizukuGeneration)
        assertFalse(replacement.allowSession)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun finalReusePackageReadIdentityRoundTripCannotRestoreSessionAllowance() = runTest {
        shizukuIdentity.value = null
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        every { shizuku.refreshState() } answers {
            var reads = 0
            every { packages.target(any()) } answers {
                if (++reads == 3) shizukuRoundTrip()
                target
            }
            Unit
        }
        assertTrue(runCatching { manager.bind(target.packageName, context, execution) }.exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(shizukuIdentity.value)
        assertNull(manager.activePackage.value)
        assertNull(permissions.pendingRequest.value)
        assertTrue(lease.screenshots.isEmpty())
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, id, id) }
        verify(exactly = 1) { bridge.activate(any(), any()) }
        every { shizuku.refreshState() } returns Unit
        every { packages.target(any()) } answers { target }
        val replacement = bindApproved()
        assertNotEquals(lease.id, replacement.id)
        assertEquals(shizukuGeneration, replacement.shizukuGeneration)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun refreshDiscoveringANewShizukuIdentityRevokesSessionReuse() = runTest {
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        every { shizuku.refreshState() } answers { shizukuIdentity.value = ShizukuIdentity(2000, "connection-b"); Unit }
        failure("DEVICE_SESSION_EXPIRED") { manager.bind(target.packageName, context, execution) }
        assertNull(manager.activePackage.value)
        assertTrue(lease.screenshots.isEmpty())
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, id, id) }
        assertNull(permissions.pendingRequest.value)
        val replacement = bindApproved()
        assertNotEquals(lease.id, replacement.id)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun serviceReconnectCannotReuseSessionApprovalWithoutAnExplicitLeaseCheck() = runTest {
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        generation++
        val replacement = bindApproved()
        assertNotEquals(lease.id, replacement.id)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun disconnectionAndSourceRevocationDuringBindCannotLeaveReusableApproval() = runTest {
        val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
        connected = false
        failure("DEVICE_ACCESSIBILITY_REQUIRED") { manager.bind(target.packageName, context, execution) }
        assertNull(manager.activePackage.value)
        connected = true
        val second = bindApproved(PermissionChoice.ALWAYS_SESSION)
        assertNotEquals(first.id, second.id)
        sourceCurrent = false
        assertTrue(runCatching { manager.bind(target.packageName, context, execution) }.exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(manager.activePackage.value)
        sourceCurrent = true
        val replacement = bindApproved()
        assertNotEquals(second.id, replacement.id)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun boundLeaseUsesThePostActivationBridgeGeneration() = runTest {
        val before = generation
        val lease = bindApproved()
        assertEquals(before + 1, generation)
        assertEquals(generation, lease.serviceGeneration)
        assertSame(lease, manager.current(context, execution))
        val image = image(lease.serviceGeneration)
        val id = manager.screenshot(lease, image)
        assertSame(image, manager.images(lease, id, id).first)
    }

    @Test
    fun rejectionDoesNotActivateOrPublishASession() = runTest {
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        permissions.resolve(requireNotNull(permissions.pendingRequest.value).id, PermissionChoice.REJECT)
        assertTrue(binding.await().exceptionOrNull() is DeviceUserRejected)
        assertNull(manager.activePackage.value)
        verify(exactly = 0) { bridge.activate(any(), any()) }
        val replacement = bindApproved()
        assertFalse(replacement.allowSession)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun cancelledApprovalCannotLeaveSessionAllowanceOrApproveAReplacement() = runTest {
        val binding = async { manager.bind(target.packageName, context, execution) }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        binding.cancelAndJoin()
        assertNull(permissions.pendingRequest.value)
        assertNull(manager.activePackage.value)
        verify(exactly = 0) { bridge.activate(any(), any()) }
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        val replacement = bindApproved()
        assertFalse(replacement.allowSession)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun cancellationDuringActivationCannotCommitSessionAllowance() = runTest {
        val binding = async { manager.bind(target.packageName, context, execution) }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        every { bridge.activate(any(), any()) } answers {
            if (secondArg<Long>() != generation) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
            generation++
            binding.cancel()
            generation
        }
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        binding.join()
        assertTrue(binding.isCancelled)
        assertNull(manager.activePackage.value)
        assertNull(permissions.pendingRequest.value)
        every { bridge.activate(any(), any()) } answers {
            if (secondArg<Long>() != generation) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
            ++generation
        }
        val replacement = bindApproved()
        assertFalse(replacement.allowSession)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun stopDuringActivationCannotCommitOrRestoreSessionAllowance() = runTest {
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        var stopDuringActivation = true
        every { bridge.activate(any(), any()) } answers {
            if (secondArg<Long>() != generation) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
            val activated = ++generation
            if (stopDuringActivation) manager.stop(context)
            activated
        }
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        assertTrue(binding.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(manager.activePackage.value)
        assertNull(permissions.pendingRequest.value)
        stopDuringActivation = false
        val replacement = bindApproved()
        assertFalse(replacement.allowSession)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun sourceOrTargetChangeDuringActivationCannotCommitSessionAllowance() = runTest {
        listOf(false, true).forEach { changeSource ->
            val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
            runCurrent()
            val request = requireNotNull(permissions.pendingRequest.value)
            every { bridge.activate(any(), any()) } answers {
                if (secondArg<Long>() != generation) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
                if (changeSource) sourceCurrent = false else target = target.copy(versionCode = target.versionCode + 1)
                ++generation
            }
            permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
            assertTrue(binding.await().exceptionOrNull() is ExecutionSourceChangedException)
            assertNull(manager.activePackage.value)
            assertNull(permissions.pendingRequest.value)
            sourceCurrent = true
            every { bridge.activate(any(), any()) } answers {
                if (secondArg<Long>() != generation) throw DeviceFailure("DEVICE_SESSION_INVALIDATED")
                ++generation
            }
            val replacement = bindApproved()
            assertFalse(replacement.allowSession)
        }
    }

    @Test
    fun stopDuringTheFinalReusePackageReadCannotRestoreTheOldLease() = runTest {
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        every { shizuku.refreshState() } answers {
            var reads = 0
            every { packages.target(any()) } answers {
                if (++reads == 3) manager.stop(context)
                target
            }
            Unit
        }
        assertTrue(runCatching { manager.bind(target.packageName, context, execution) }.exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(manager.activePackage.value)
        assertTrue(lease.screenshots.isEmpty())
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, id, id) }
        verify(exactly = 1) { bridge.activate(any(), any()) }
        every { shizuku.refreshState() } returns Unit
        every { packages.target(any()) } answers { target }
        val replacement = bindApproved()
        assertNotEquals(lease.id, replacement.id)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun cancellationDuringReuseRevokesThePreviouslyAllowedLease() = runTest {
        val lease = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val binding = async(start = CoroutineStart.LAZY) { manager.bind(target.packageName, context, execution) }
        every { shizuku.refreshState() } answers { binding.cancel(); Unit }
        binding.start()
        binding.join()
        assertTrue(binding.isCancelled)
        assertNull(manager.activePackage.value)
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 1) { bridge.activate(any(), any()) }
        every { shizuku.refreshState() } returns Unit
        val replacement = bindApproved()
        assertNotEquals(lease.id, replacement.id)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun disconnectedBridgeAndMissingOwnerCannotRequestConfirmation() = runTest {
        connected = false
        failure("DEVICE_ACCESSIBILITY_REQUIRED") { manager.bind(target.packageName, context, execution) }
        connected = true
        failure("DEVICE_SESSION_REQUIRED") { manager.bind(target.packageName, context.copy(sessionId = null), execution) }
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 0) { bridge.activate(any(), any()) }
    }

    @Test
    fun pluginAndMismatchedOrUnavailableWorkspaceSourcesCannotBind() = runTest {
        val plugin = WorkspaceRef.plugin("sample.plugin", "cloud", "project")
        val backend = mockk<ExecutionBackend>()
        every { backend.instanceId } returns plugin.backendInstanceId
        val pluginExecution = WorkspaceExecutionContext(
            ExecutionMode.LOCAL_PROOT, "plugin-source", mockk(), null, null,
            workspaceRef = plugin, executionBackend = backend, checkSource = {},
        )
        assertTrue(runCatching { manager.bind(target.packageName, context, pluginExecution) }.exceptionOrNull() is ExecutionSourceChangedException)
        val other = execution(ref = WorkspaceRef.nativeLocal("different-profile", "/work/project"))
        assertTrue(runCatching { manager.bind(target.packageName, context, other) }.exceptionOrNull() is ExecutionSourceChangedException)
        selected.value = WorkspaceRepository.Selection(selected.value.workspace!!.copy(available = false))
        assertTrue(runCatching { manager.bind(target.packageName, context, execution) }.exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 0) { packages.target(any()) }
        verify(exactly = 0) { bridge.activate(any(), any()) }
    }

    @Test
    fun targetIdentityChangeDuringApprovalCannotBind() = runTest {
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        target = target.copy(versionCode = target.versionCode + 1)
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        assertTrue(binding.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(manager.activePackage.value)
        verify(exactly = 0) { bridge.activate(any(), any()) }
        val replacement = bindApproved()
        assertFalse(replacement.allowSession)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun serviceReconnectDuringApprovalCannotBind() = runTest {
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        generation++
        permissions.resolve(requireNotNull(permissions.pendingRequest.value).id, PermissionChoice.ONCE)
        assertTrue(binding.await().exceptionOrNull() is ExecutionSourceChangedException)
        verify(exactly = 0) { bridge.activate(any(), any()) }
    }

    @Test
    fun reconnectDuringTheFinalPackageIdentityReadCannotBeHiddenByPostActivationGeneration() = runTest {
        val initialGeneration = generation
        every { shizuku.refreshState() } answers {
            every { packages.target(target.packageName) } answers { generation++; target }
            Unit
        }
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        permissions.resolve(requireNotNull(permissions.pendingRequest.value).id, PermissionChoice.ONCE)
        assertTrue(binding.await().isFailure)
        assertNull(manager.activePackage.value)
        verify(exactly = 1) { bridge.activate(target, initialGeneration) }
    }

    @Test
    fun stopAllRevokesAPendingBindEvenWhenTheSourceHasNotChanged() = runTest {
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        manager.stopAll()
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        assertTrue(binding.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(manager.activePackage.value)
        verify(exactly = 0) { bridge.activate(any(), any()) }
        val replacement = bindApproved()
        assertFalse(replacement.allowSession)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun lateSessionApprovalCannotReplaceOrRevokeANewerOwnersLease() = runTest {
        val stale = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val old = requireNotNull(permissions.pendingRequest.value)
        manager.stopAll()
        val other = context.copy(sessionId = "other-owner")
        val replacement = bindApproved(agent = other)
        permissions.resolve(old.id, PermissionChoice.ALWAYS_SESSION)
        assertTrue(stale.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertSame(replacement, manager.current(other, execution))
        assertFalse(replacement.allowSession)
        assertNull(permissions.pendingRequest.value)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun supersededSameOwnerApprovalCannotClearTheReplacementPendingOwner() = runTest {
        val stale = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val old = requireNotNull(permissions.pendingRequest.value)
        val replacement = async { manager.bind(target.packageName, context, execution) }
        runCurrent()
        permissions.resolve(old.id, PermissionChoice.ALWAYS_SESSION)
        assertTrue(stale.await().exceptionOrNull() is ExecutionSourceChangedException)
        val fresh = requireNotNull(permissions.pendingRequest.value)
        assertNotEquals(old.id, fresh.id)
        assertFalse(replacement.isCompleted)
        failure("DEVICE_BUSY") { manager.bind(target.packageName, context.copy(sessionId = "other-owner"), execution) }
        assertEquals(fresh.id, permissions.pendingRequest.value?.id)
        permissions.resolve(fresh.id, PermissionChoice.ONCE)
        val lease = replacement.await()
        assertFalse(lease.allowSession)
        assertSame(lease, manager.current(context, execution))
        assertNull(permissions.pendingRequest.value)
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun anotherOwnerCannotCancelAPendingNativeBindApproval() = runTest {
        val binding = async { manager.bind(target.packageName, context, execution) }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        failure("DEVICE_SESSION_REQUIRED") { manager.stop(context.copy(sessionId = "other-owner")) }
        runCurrent()
        assertFalse(binding.isCompleted)
        assertEquals(request.id, permissions.pendingRequest.value?.id)
        permissions.resolve(request.id, PermissionChoice.ONCE)
        assertEquals(target.packageName, binding.await().target.packageName)
    }

    @Test
    fun owningSessionStopWithdrawsItsPendingBindApproval() = runTest {
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        manager.stop(context)
        advanceTimeBy(151)
        runCurrent()
        assertTrue(binding.await().exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(permissions.pendingRequest.value)
        assertNull(manager.activePackage.value)
        verify(exactly = 0) { bridge.activate(any(), any()) }
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        val replacement = bindApproved()
        assertFalse(replacement.allowSession)
    }

    @Test
    fun anotherOwnerCannotReadStopOrReplaceTheActiveLease() = runTest {
        val lease = bindApproved()
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        val other = context.copy(sessionId = "other-owner")
        failure("DEVICE_SESSION_REQUIRED") { manager.current(other, execution) }
        failure("DEVICE_SESSION_REQUIRED") { manager.stop(other) }
        failure("DEVICE_BUSY") { manager.bind(target.packageName, other, execution) }
        assertSame(lease, manager.current(context, execution))
        assertEquals(1, lease.screenshots.size)
        assertEquals(manager.images(lease, id, id).first, lease.screenshots[id])
        assertNull(permissions.pendingRequest.value)
    }

    @Test
    fun accessibilityDisconnectionInvalidatesTheLeaseAndAllImages() = runTest {
        val lease = bindApproved()
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        connected = false
        assertInvalidated(lease, id)
        connected = true
        failure("DEVICE_SESSION_REQUIRED") { manager.current(context, execution) }
    }

    @Test
    fun accessibilityReconnectGenerationInvalidatesTheLeaseAndAllImages() = runTest {
        val lease = bindApproved()
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        generation++
        assertInvalidated(lease, id)
    }

    @Test
    fun changedVersionSignerOrUidInvalidatesTheLeaseAndAllImages() = runTest {
        val initial = target
        val changes = listOf(
            initial.copy(versionCode = initial.versionCode + 1),
            initial.copy(signers = setOf("signer-b")),
            initial.copy(uid = initial.uid + 1),
        )
        changes.forEach { replacement ->
            target = initial
            val lease = bindApproved()
            val id = manager.screenshot(lease, image(lease.serviceGeneration))
            target = replacement
            assertInvalidated(lease, id)
        }
    }

    @Test
    fun targetLosingTestEligibilityInvalidatesStoredImages() = runTest {
        val lease = bindApproved()
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        every { packages.target(target.packageName) } throws DeviceFailure("DEVICE_TARGET_NOT_ALLOWED")
        assertInvalidated(lease, id)
    }

    @Test
    fun shizukuReconnectOrIdentityLossInvalidatesStoredImages() = runTest {
        listOf<ShizukuIdentity?>(ShizukuIdentity(2000, "connection-b"), ShizukuIdentity(0, "connection-a"), null).forEach { replacement ->
            shizukuIdentity.value = ShizukuIdentity(2000, "connection-a")
            val lease = bindApproved()
            val id = manager.screenshot(lease, image(lease.serviceGeneration))
            shizukuIdentity.value = replacement
            assertInvalidated(lease, id)
        }
    }

    @Test
    fun sourceIdentityChangeRevokesTheLeaseInsteadOfReusingSameWorkspaceImages() = runTest {
        val lease = bindApproved()
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        failure("DEVICE_SESSION_EXPIRED") { manager.check(lease, execution(identity = "delegation-b")) }
        assertTrue(lease.screenshots.isEmpty())
        assertNull(manager.activePackage.value)
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, id, id) }
    }

    @Test
    fun selectionRoundTripCannotReviveThePreviousLeaseOrImages() = runTest {
        val lease = bindApproved()
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        val workspace = selected.value.workspace
        selected.value = WorkspaceRepository.Selection(workspace)
        val failure = runCatching { manager.check(lease, execution) }.exceptionOrNull()
        assertTrue(failure is DeviceFailure && failure.code == "DEVICE_SESSION_EXPIRED")
        assertTrue(lease.screenshots.isEmpty())
        assertNull(manager.activePackage.value)
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, id, id) }
    }

    @Test
    fun sourceRevocationClearsTheActivePackageAndImagesBeforePropagating() = runTest {
        val lease = bindApproved()
        val id = manager.screenshot(lease, image(lease.serviceGeneration))
        sourceCurrent = false
        assertTrue(runCatching { manager.check(lease, execution) }.exceptionOrNull() is ExecutionSourceChangedException)
        assertTrue(lease.screenshots.isEmpty())
        assertNull(manager.activePackage.value)
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, id, id) }
        sourceCurrent = true
        failure("DEVICE_SESSION_REQUIRED") { manager.current(context, execution) }
    }

    @Test
    fun stoppingAndRebindingRequiresFreshConfirmationAndNeverRevivesOldImageIds() = runTest {
        val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(first, image(first.serviceGeneration))
        manager.stop(context)
        assertNull(manager.activePackage.value)
        assertTrue(first.screenshots.isEmpty())
        failure("DEVICE_SESSION_EXPIRED") { manager.screenshot(first, image(first.serviceGeneration)) }
        failure("DEVICE_SESSION_EXPIRED") { manager.images(first, id, id) }
        val second = bindApproved()
        assertNotEquals(first.id, second.id)
        assertTrue(second.screenshots.isEmpty())
        failure("DEVICE_SCREENSHOT_UNKNOWN") { manager.images(second, id, id) }
    }

    @Test
    fun stopAllRevokesAnActiveSessionAllowanceAndItsImages() = runTest {
        val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
        val id = manager.screenshot(first, image(first.serviceGeneration))
        manager.stopAll()
        assertNull(manager.activePackage.value)
        assertTrue(first.screenshots.isEmpty())
        failure("DEVICE_SESSION_EXPIRED") { manager.images(first, id, id) }
        val replacement = bindApproved()
        assertNotEquals(first.id, replacement.id)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun stopDuringReuseCannotRestoreTheSessionAllowance() = runTest {
        val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
        every { shizuku.refreshState() } answers { manager.stop(context); Unit }
        assertTrue(runCatching { manager.bind(target.packageName, context, execution) }.exceptionOrNull() is ExecutionSourceChangedException)
        assertNull(manager.activePackage.value)
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 1) { bridge.activate(any(), any()) }
        every { shizuku.refreshState() } returns Unit
        val replacement = bindApproved()
        assertNotEquals(first.id, replacement.id)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun sourceInvalidationRevokesOnlyTheMatchingOwnerAndSourceSessionAllowance() = runTest {
        val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
        manager.invalidateSource(context.copy(sessionId = "other-owner"), execution)
        manager.invalidateSource(context, execution(identity = "delegation-b"))
        assertSame(first, manager.current(context, execution))
        manager.invalidateSource(context, execution)
        assertNull(manager.activePackage.value)
        val replacement = bindApproved()
        assertNotEquals(first.id, replacement.id)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun rejectingANewTargetCannotRestoreThePreviousTargetsSessionAllowance() = runTest {
        val original = target
        val first = bindApproved(PermissionChoice.ALWAYS_SESSION)
        target = target.copy(packageName = "com.example.other")
        val binding = async { runCatching { manager.bind(target.packageName, context, execution) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        assertNull(manager.activePackage.value)
        permissions.resolve(request.id, PermissionChoice.REJECT)
        assertTrue(binding.await().exceptionOrNull() is DeviceUserRejected)
        target = original
        val replacement = bindApproved()
        assertNotEquals(first.id, replacement.id)
        assertFalse(replacement.allowSession)
    }

    @Test
    fun rebindingByTheSameOwnerClearsTheReplacedLeasesImages() = runTest {
        val first = bindApproved()
        val id = manager.screenshot(first, image(first.serviceGeneration))
        val second = bindApproved()
        assertNotEquals(first.id, second.id)
        assertTrue(first.screenshots.isEmpty())
        assertSame(second, manager.current(context, execution))
        failure("DEVICE_SESSION_EXPIRED") { manager.images(first, id, id) }
    }

    @Test
    fun screenshotsAreGenerationBoundAndOnlyTheNewestFourIdsRemain() = runTest {
        val lease = bindApproved()
        failure("DEVICE_IMAGE_LIMIT") { manager.screenshot(lease, image(lease.serviceGeneration - 1)) }
        assertTrue(lease.screenshots.isEmpty())
        val ids = List(5) { manager.screenshot(lease, image(lease.serviceGeneration, it.toByte())) }
        assertEquals(4, lease.screenshots.size)
        failure("DEVICE_SCREENSHOT_UNKNOWN") { manager.images(lease, ids.first(), ids.last()) }
        assertEquals(1.toByte(), manager.images(lease, ids[1], ids.last()).first.png.single())
        assertEquals(4.toByte(), manager.images(lease, ids[1], ids.last()).second.png.single())
    }

    private suspend fun TestScope.bindApproved(
        choice: PermissionChoice = PermissionChoice.ONCE,
        agent: AgentContext = context,
        source: WorkspaceExecutionContext = execution,
    ): DeviceLease {
        val binding = async { manager.bind(target.packageName, agent, source) }
        runCurrent()
        val request = requireNotNull(permissions.pendingForSession(requireNotNull(agent.sessionId)))
        assertFalse(binding.isCompleted)
        assertTrue(request.reviewInApp)
        assertTrue(request.allowDeviceSession)
        assertTrue(request.canAllowSession)
        assertNull(request.sessionGrant)
        permissions.resolve(request.id, choice)
        return binding.await().also {
            assertEquals(choice == PermissionChoice.ALWAYS_SESSION, it.allowSession)
            assertEquals(shizukuGeneration, it.shizukuGeneration)
        }
    }

    private suspend fun assertInvalidated(lease: DeviceLease, imageId: String) {
        failure("DEVICE_SESSION_EXPIRED") { manager.check(lease, execution) }
        assertNull(manager.activePackage.value)
        assertTrue(lease.screenshots.isEmpty())
        failure("DEVICE_SESSION_EXPIRED") { manager.images(lease, imageId, imageId) }
        failure("DEVICE_SESSION_REQUIRED") { manager.current(context, execution) }
    }

    private fun shizukuRoundTrip() {
        shizukuGeneration++
        shizukuIdentity.value = ShizukuIdentity(2000, "connection-transient")
        shizukuGeneration++
        shizukuIdentity.value = null
    }

    private fun execution(identity: String = "delegation-a", ref: WorkspaceRef = this.ref) = WorkspaceExecutionContext(
        ExecutionMode.LOCAL_PROOT, identity, mockk(), null, null, workspaceRef = ref,
        checkSource = { if (!sourceCurrent) throw ExecutionSourceChangedException() },
    )

    private fun image(generation: Long, content: Byte = 0) = DeviceCapturedImage(byteArrayOf(content), 1, 1, 0, 10, generation, 100)

    private suspend fun failure(code: String, block: suspend () -> Unit) {
        val thrown = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected $code but was $thrown", thrown is DeviceFailure)
        assertEquals(code, (thrown as DeviceFailure).code)
    }
}
