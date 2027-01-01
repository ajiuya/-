package com.aicode.feature.devicedebug

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import com.aicode.core.util.ApkInstaller
import com.aicode.feature.apkanalysis.domain.BinaryXmlFixture
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.permission.SessionPermissionGrantRepository
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.devicedebug.domain.DeviceApproval
import com.aicode.feature.devicedebug.domain.DeviceFailure
import com.aicode.feature.devicedebug.domain.DeviceInstallManager
import com.aicode.feature.devicedebug.domain.DevicePackages
import com.aicode.feature.devicedebug.domain.DeviceSessionManager
import com.aicode.feature.devicedebug.domain.DeviceTarget
import com.aicode.feature.devicedebug.domain.DeviceUserRejected
import com.aicode.feature.devicedebug.domain.deviceDigest
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.ExecutionSourceChangedException
import com.aicode.feature.workspace.domain.RootRead
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import com.aicode.feature.workspace.domain.WorkspaceRootRead
import com.aicode.feature.workspace.domain.model.Workspace
import com.aicode.feature.workspace.domain.model.WorkspaceRef
import com.android.apksig.ApkVerifier
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@OptIn(ExperimentalCoroutinesApi::class)
class DeviceInstallManagerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val app = mockk<Context>()
    private val reader = mockk<WorkspaceRootRead>()
    private val root = mockk<RootRead>()
    private val packages = mockk<DevicePackages>()
    private val sessions = mockk<DeviceSessionManager>()
    private val workspaces = mockk<WorkspaceRepository>()
    private val grants = mockk<SessionPermissionGrantRepository>(relaxed = true)
    private val permissions = ToolPermissionManager(grants)
    private val verifier = mockk<ApkVerifier>()
    private val verified = mockk<ApkVerifier.Result>()
    private val certificate = mockk<X509Certificate>()
    private val signerBytes = "fixture signing certificate".toByteArray()
    private val target = DeviceTarget("com.example.debug", 12001, 42, setOf(deviceDigest(signerBytes)))
    private val ref = WorkspaceRef.nativeLocal("profile", "/work/project")
    private val selected = MutableStateFlow(WorkspaceRepository.Selection(Workspace("project", "/work/project", ref = ref)))
    private val context = AgentContext(null, null, "/work/project", null, sessionId = "owner", recoveryRunId = "run")
    private val path = "~/workspace/build/app-debug.apk"
    private val copies = mutableListOf<File>()
    private var sourceBytes = apkFixture()
    private var sourceCurrent = true
    private var installed: DeviceTarget? = null
    private lateinit var archive: PackageInfo
    private lateinit var execution: WorkspaceExecutionContext
    private lateinit var manager: DeviceInstallManager
    private val check = { if (!sourceCurrent) throw ExecutionSourceChangedException() }

    @Before
    fun setUp() {
        every { app.cacheDir } returns temporary.newFolder("cache")
        every { app.packageName } returns "com.ajiu.debug"
        every { app.getString(any<Int>()) } returns "Review installation"
        every { app.getString(any<Int>(), *anyVararg()) } returns "Review fixed APK identity"
        every { workspaces.selection } returns selected
        every { reader.capture("~/workspace", any(), any(), false) } returns root
        every { root.openRead(path, any(), false) } answers { ByteArrayInputStream(sourceBytes.copyOf()) }
        every { root.checkCurrent() } returns Unit
        archive = PackageInfo().apply {
            packageName = target.packageName
            setLongVersionCode(target.versionCode)
            applicationInfo = ApplicationInfo().apply { flags = ApplicationInfo.FLAG_DEBUGGABLE }
        }
        every { packages.archive(any()) } answers { copies += File(firstArg<String>()); archive }
        val targetValidator = DevicePackages(app)
        every { packages.validateTarget(any()) } answers { targetValidator.validateTarget(firstArg<PackageInfo>()) }
        every { packages.identity(any()) } returns target
        every { packages.target(target.packageName) } answers { installed ?: throw DeviceFailure("DEVICE_APP_NOT_INSTALLED") }
        every { certificate.encoded } returns signerBytes
        every { verified.isVerified } returns true
        every { verified.signerCertificates } returns listOf(certificate)
        every { verifier.verify() } returns verified
        mockkConstructor(ApkVerifier.Builder::class)
        every { anyConstructed<ApkVerifier.Builder>().setMinCheckedPlatformVersion(26) } answers { self as ApkVerifier.Builder }
        every { anyConstructed<ApkVerifier.Builder>().build() } returns verifier
        mockkObject(ApkInstaller)
        every { ApkInstaller.canInstall(app) } returns true
        every { ApkInstaller.install(app, any(), true, any()) } answers {
            lastArg<() -> Unit>().invoke()
            ApkInstaller.Result.STARTED
        }
        every { sessions.stop(any()) } returns Unit
        execution = execution()
        manager = DeviceInstallManager(app, reader, packages, sessions, DeviceApproval(permissions), workspaces)
    }

    @After
    fun tearDown() {
        unmockkConstructor(ApkVerifier.Builder::class)
        unmockkObject(ApkInstaller)
    }

    @Test
    fun prepareMakesAnOwnedFixedCopyAndDoesNotRequestApprovalOrOpenTheInstaller() = runTest {
        val original = sourceBytes.copyOf()
        val prepared = prepare()
        val copy = copies.single()
        assertTrue(copy.isFile)
        assertArrayEquals(original, copy.readBytes())
        assertEquals(JsonPrimitive(deviceDigest(original)), prepared["sha256"])
        assertEquals(JsonPrimitive("prepared"), prepared["state"])
        assertEquals(JsonPrimitive(target.packageName), prepared["packageName"])
        assertFalse(prepared.containsKey("path"))
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
        verify(exactly = 0) { sessions.stop(any()) }
        verify(exactly = 1) { root.openRead(path, 256L * 1024 * 1024, false) }
    }

    @Test
    fun prepareAcceptsAReleaseArchiveWithoutRequestingApprovalOrOpeningTheInstaller() = runTest {
        requireNotNull(archive.applicationInfo).flags = 0
        val prepared = prepare()
        assertEquals(0, requireNotNull(archive.applicationInfo).flags)
        assertEquals(JsonPrimitive("prepared"), prepared["state"])
        assertEquals(JsonPrimitive(target.packageName), prepared["packageName"])
        assertTrue(copies.single().isFile)
        assertArrayEquals(sourceBytes, copies.single().readBytes())
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 1) { packages.validateTarget(archive) }
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
        verify(exactly = 0) { sessions.stop(any()) }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun prepareRejectsSystemUpdatedSystemOwnAndSharedUidArchivesWithoutApprovalOrInstaller() = runTest {
        listOf(0, ApplicationInfo.FLAG_DEBUGGABLE).forEach { flags ->
            listOf(
                PackageInfo().apply {
                    packageName = target.packageName
                    applicationInfo = ApplicationInfo().apply { this.flags = flags or ApplicationInfo.FLAG_SYSTEM }
                },
                PackageInfo().apply {
                    packageName = target.packageName
                    applicationInfo = ApplicationInfo().apply { this.flags = flags or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP }
                },
                PackageInfo().apply {
                    packageName = app.packageName
                    applicationInfo = ApplicationInfo().apply { this.flags = flags }
                },
                PackageInfo().apply {
                    packageName = target.packageName
                    applicationInfo = ApplicationInfo().apply { this.flags = flags }
                    sharedUserId = "com.example.shared"
                },
            ).forEach { candidate ->
                archive = candidate
                failure("DEVICE_TARGET_NOT_ALLOWED") { prepare() }
                assertTrue(copies.none { it.exists() })
                assertNull(permissions.pendingRequest.value)
            }
        }
        verify(exactly = 0) { verifier.verify() }
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
        verify(exactly = 0) { sessions.stop(any()) }
    }

    @Test
    fun installRequiresFreshNativeConfirmationAndUsesThePreparedCopyEvenIfWorkspaceFileChanges() = runTest {
        val original = sourceBytes.copyOf()
        val id = prepare().id()
        sourceBytes = "replacement workspace APK".toByteArray()
        val installation = async { manager.install(id, context, execution, check) }
        runCurrent()
        val request = requireNotNull(permissions.pendingForSession("owner"))
        assertEquals("deviceInstall", request.toolName)
        assertTrue(request.reviewInApp)
        assertFalse(request.canAllowSession)
        assertNull(request.sessionGrant)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
        permissions.resolve(request.id, PermissionChoice.ALWAYS_SESSION)
        runCurrent()
        assertFalse(installation.isCompleted)
        permissions.resolve(request.id, PermissionChoice.ONCE)
        val result = installation.await()
        assertEquals(JsonPrimitive("awaiting_system_installation"), result["state"])
        assertEquals(JsonPrimitive(true), result["userConfirmationRequired"])
        assertFalse(result.containsKey("success"))
        assertArrayEquals(original, copies.single().readBytes())
        verify(exactly = 1) { ApkInstaller.install(app, copies.single(), true, any()) }
        verify(exactly = 1) { sessions.stop(context) }
        verify(exactly = 1) { root.openRead(any(), any(), any()) }
        coVerify(exactly = 0) { grants.allow(any(), any()) }
    }

    @Test
    fun rejectingNativeConfirmationNeverStartsTheInstallerOrStopsTheDeviceSession() = runTest {
        val id = prepare().id()
        val installation = async { runCatching { manager.install(id, context, execution, check) } }
        runCurrent()
        permissions.resolve(requireNotNull(permissions.pendingRequest.value).id, PermissionChoice.REJECT)
        assertTrue(installation.await().exceptionOrNull() is DeviceUserRejected)
        assertEquals(JsonPrimitive("prepared"), manager.status(id, context, execution)["state"])
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
        verify(exactly = 0) { sessions.stop(any()) }
    }

    @Test
    fun fixedCopyTamperingBeforeApprovalIsRejectedWithoutShowingARequest() = runTest {
        val id = prepare().id()
        copies.single().writeBytes(ByteArray(sourceBytes.size) { 0x5a })
        failure("DEVICE_INSTALL_SOURCE_CHANGED") { manager.install(id, context, execution, check) }
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun equalSizeTamperingWhileApprovalIsOpenIsRehashedBeforeDispatch() = runTest {
        val id = prepare().id()
        val installation = async { runCatching { manager.install(id, context, execution, check) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        copies.single().writeBytes(ByteArray(sourceBytes.size) { 0x5a })
        permissions.resolve(request.id, PermissionChoice.ONCE)
        assertEquals("DEVICE_INSTALL_SOURCE_CHANGED", (installation.await().exceptionOrNull() as DeviceFailure).code)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
        verify(exactly = 0) { sessions.stop(any()) }
    }

    @Test
    fun ownerAndDelegationSourceMustMatchBothForInstallAndStatus() = runTest {
        val id = prepare().id()
        val wrongOwner = context.copy(sessionId = "other-owner")
        val wrongSource = execution(identity = "delegation-b")
        failure("DEVICE_INSTALL_EXPIRED") { manager.install(id, wrongOwner, execution, check) }
        failure("DEVICE_INSTALL_EXPIRED") { manager.status(id, wrongOwner, execution) }
        failure("DEVICE_INSTALL_EXPIRED") { manager.install(id, context, wrongSource, check) }
        assertFalse(copies.single().exists())
        failure("DEVICE_INSTALL_UNKNOWN") { manager.status(id, context, wrongSource) }
        val statusId = prepare().id()
        failure("DEVICE_INSTALL_EXPIRED") { manager.status(statusId, context, wrongSource) }
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun workspaceSelectionRoundTripCannotAuthorizeAnOldPreparedCopy() = runTest {
        val id = prepare().id()
        selected.value = WorkspaceRepository.Selection(selected.value.workspace)
        failure("DEVICE_INSTALL_EXPIRED") { manager.install(id, context, execution, check) }
        assertFalse(copies.single().exists())
        failure("DEVICE_INSTALL_UNKNOWN") { manager.status(id, context, execution) }
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun selectionChangeDuringApprovalIsRecheckedBeforeDispatch() = runTest {
        val id = prepare().id()
        val installation = async { runCatching { manager.install(id, context, execution, check) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        selected.value = WorkspaceRepository.Selection(selected.value.workspace)
        permissions.resolve(request.id, PermissionChoice.ONCE)
        assertEquals("DEVICE_INSTALL_EXPIRED", (installation.await().exceptionOrNull() as DeviceFailure).code)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun sourceRevocationDuringApprovalPreventsInstallerDispatch() = runTest {
        val id = prepare().id()
        val installation = async { runCatching { manager.install(id, context, execution, check) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        sourceCurrent = false
        permissions.resolve(request.id, PermissionChoice.ONCE)
        assertTrue(installation.await().exceptionOrNull() is ExecutionSourceChangedException)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun preparedCopyExpiresAfterFifteenElapsedMinutesNotAtTheInclusiveBoundary() = runTest {
        val id = prepare().id()
        ShadowSystemClock.advanceBy(Duration.ofMinutes(15))
        assertEquals(JsonPrimitive("prepared"), manager.status(id, context, execution)["state"])
        ShadowSystemClock.advanceBy(Duration.ofMillis(1))
        failure("DEVICE_INSTALL_EXPIRED") { manager.status(id, context, execution) }
        assertFalse(copies.single().exists())
        failure("DEVICE_INSTALL_UNKNOWN") { manager.install(id, context, execution, check) }
        assertNull(permissions.pendingRequest.value)
    }

    @Test
    fun preparedCopyExpiringWhileNativeConfirmationIsOpenCannotBeDispatched() = runTest {
        val id = prepare().id()
        val installation = async { runCatching { manager.install(id, context, execution, check) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(15).plusMillis(1))
        permissions.resolve(request.id, PermissionChoice.ONCE)
        assertEquals("DEVICE_INSTALL_EXPIRED", (installation.await().exceptionOrNull() as DeviceFailure).code)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun alreadyRequestedInstallNeverReopensTheInstallerEvenBeforeStatusMatches() = runTest {
        val id = prepare().id()
        installApproved(id)
        failure("DEVICE_INSTALL_ALREADY_REQUESTED") { manager.install(id, context, execution, check) }
        assertNull(permissions.pendingRequest.value)
        assertEquals(JsonPrimitive("awaiting_system_installation"), manager.status(id, context, execution)["state"])
        verify(exactly = 1) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun startingTheInstallerIsNotSuccessfulInstallationAndNonmatchingIdentityStaysPending() = runTest {
        val id = prepare().id()
        assertEquals(JsonPrimitive("awaiting_system_installation"), installApproved(id)["state"])
        listOf<DeviceTarget?>(null, target.copy(versionCode = 41), target.copy(versionCode = 43), target.copy(signers = setOf("unrelated"))).forEach { current ->
            installed = current
            val status = manager.status(id, context, execution)
            assertEquals(JsonPrimitive("awaiting_system_installation"), status["state"])
            assertFalse(status.containsKey("success"))
            assertFalse(status.containsKey("installedByThisRequest"))
        }
    }

    @Test
    fun matchingStatusIsOnlyAnInstalledIdentityObservationEvenIfNoInstallWasRequested() = runTest {
        val id = prepare().id()
        installed = target
        val status = manager.status(id, context, execution)
        assertEquals(JsonPrimitive("installed_identity_matches"), status["state"])
        assertFalse(status.containsKey("success"))
        assertFalse(status.containsKey("installedByThisRequest"))
        assertNull(permissions.pendingRequest.value)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
        installed = target.copy(signers = setOf("changed"))
        assertEquals(JsonPrimitive("prepared"), manager.status(id, context, execution)["state"])
    }

    @Test
    fun installerPermissionAndNoHandlerErrorsAreNotReportedAsInstallationSuccess() = runTest {
        val id = prepare().id()
        every { ApkInstaller.canInstall(app) } returns false
        val denied = installApprovedResult(id)
        assertEquals("DEVICE_INSTALL_PERMISSION_REQUIRED", (denied.exceptionOrNull() as DeviceFailure).code)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
        every { ApkInstaller.canInstall(app) } returns true
        every { ApkInstaller.install(app, any(), true, any()) } returns ApkInstaller.Result.NO_HANDLER
        val noHandler = installApprovedResult(id)
        assertEquals("DEVICE_INSTALLER_UNAVAILABLE", (noHandler.exceptionOrNull() as DeviceFailure).code)
        assertEquals(JsonPrimitive("installation_not_started"), manager.status(id, context, execution)["state"])
        failure("DEVICE_INSTALL_ALREADY_REQUESTED") { manager.install(id, context, execution, check) }
        verify(exactly = 1) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun preparingAnotherApkDoesNotDeleteAnAlreadyRequestedInstallersFixedCopy() = runTest {
        val first = prepare().id()
        val firstCopy = copies.single()
        installApproved(first)
        val second = prepare().id()
        assertNotEquals(first, second)
        assertTrue(firstCopy.isFile)
        assertEquals(JsonPrimitive("awaiting_system_installation"), manager.status(first, context, execution)["state"])
        assertEquals(JsonPrimitive("prepared"), manager.status(second, context, execution)["state"])
        failure("DEVICE_INSTALL_ALREADY_REQUESTED") { manager.install(first, context, execution, check) }
        verify(exactly = 1) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun aNewUnrequestedPreparationReplacesOnlyTheSameOwnersUnrequestedCopy() = runTest {
        val first = prepare().id()
        val firstCopy = copies.single()
        val otherOwner = context.copy(sessionId = "other-owner")
        val other = manager.prepare(path, otherOwner, execution, check).id()
        val otherCopy = copies.last()
        val replacement = prepare().id()
        assertFalse(firstCopy.exists())
        assertTrue(otherCopy.exists())
        failure("DEVICE_INSTALL_UNKNOWN") { manager.status(first, context, execution) }
        assertEquals(JsonPrimitive("prepared"), manager.status(other, otherOwner, execution)["state"])
        assertEquals(JsonPrimitive("prepared"), manager.status(replacement, context, execution)["state"])
    }

    @Test
    fun prepareRejectsPathsOutsideWorkspaceTraversalAndNonApksBeforeReading() = runTest {
        listOf("/tmp/app.apk", "~/workspace-other/app.apk", "~/workspace/../app.apk", "~/workspace/./app.apk", "~/workspace/app.aab", "~/workspace/app.apks").forEach { candidate ->
            failure("INVALID_ARGUMENTS") { manager.prepare(candidate, context, execution, check) }
        }
        failure("DEVICE_SESSION_REQUIRED") { manager.prepare(path, context.copy(sessionId = null), execution, check) }
        verify(exactly = 0) { reader.capture(any(), any(), any(), any()) }
    }

    @Test
    fun splitApksAndInvalidSignaturesAreRejectedAndFailedCopiesAreRemoved() = runTest {
        archive.splitNames = arrayOf("feature")
        failure("DEVICE_SINGLE_APK_REQUIRED") { prepare() }
        assertTrue(copies.none { it.exists() })
        archive.splitNames = emptyArray()
        every { verified.isVerified } returns false
        failure("DEVICE_SIGNATURE_INVALID") { prepare() }
        assertTrue(copies.none { it.exists() })
        every { verified.isVerified } returns true
        every { verified.signerCertificates } returns emptyList()
        failure("DEVICE_SIGNATURE_INVALID") { prepare() }
        assertTrue(copies.none { it.exists() })
    }

    @Test
    fun verifiedSignerMustMatchArchiveMetadataAndInstalledIdentityCannotDowngradeOrChangeSigner() = runTest {
        every { packages.identity(archive) } returns target.copy(signers = setOf("different-from-verifier"))
        failure("DEVICE_SIGNATURE_INVALID") { prepare() }
        every { packages.identity(archive) } returns target
        listOf(target.copy(versionCode = 43), target.copy(signers = setOf("another-installed-signer"))).forEach { previous ->
            installed = previous
            failure("DEVICE_UPDATE_IDENTITY_MISMATCH") { prepare() }
        }
        installed = target.copy(versionCode = 41)
        assertEquals(JsonPrimitive("prepared"), prepare()["state"])
        installed = target
        assertEquals(JsonPrimitive("prepared"), prepare()["state"])
    }

    @Test
    fun selectionChangeWhilePreparingDiscardsTheCopyInsteadOfPublishingAnInstallId() = runTest {
        every { packages.identity(archive) } answers {
            selected.value = WorkspaceRepository.Selection(selected.value.workspace)
            target
        }
        failure("DEVICE_INSTALL_SOURCE_CHANGED") { prepare() }
        assertTrue(copies.none { it.exists() })
        assertNull(permissions.pendingRequest.value)
    }

    @Test
    fun installedIdentityMustStillEqualThePreparedSnapshotBeforeApproval() = runTest {
        val before = target.copy(versionCode = 41)
        listOf<DeviceTarget?>(null, before.copy(versionCode = 42), before.copy(uid = 12002), before.copy(signers = setOf("changed-signer"))).forEach { changed ->
            installed = before
            val id = prepare().id()
            installed = changed
            failure("DEVICE_UPDATE_IDENTITY_MISMATCH") { manager.install(id, context, execution, check) }
            assertNull(permissions.pendingRequest.value)
        }
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun installedIdentityAppearanceDuringApprovalCannotBeTreatedAsTheOriginallyReviewedUpdate() = runTest {
        val id = prepare().id()
        val installation = async { runCatching { manager.install(id, context, execution, check) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingRequest.value)
        installed = target.copy(versionCode = 41)
        permissions.resolve(request.id, PermissionChoice.ONCE)
        assertEquals("DEVICE_UPDATE_IDENTITY_MISMATCH", (installation.await().exceptionOrNull() as DeviceFailure).code)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun installedIdentityIsRecheckedAfterStoppingTheDeviceSession() = runTest {
        val id = prepare().id()
        every { sessions.stop(context) } answers { installed = target.copy(versionCode = 41); Unit }
        val result = installApprovedResult(id)
        assertEquals("DEVICE_UPDATE_IDENTITY_MISMATCH", (result.exceptionOrNull() as DeviceFailure).code)
        verify(exactly = 0) { ApkInstaller.install(any(), any(), any(), any()) }
    }

    @Test
    fun lastDispatchCallbackRechecksIdentityBeforeAnyInstallerCanStart() = runTest {
        val id = prepare().id()
        every { ApkInstaller.install(app, any(), true, any()) } answers {
            installed = target.copy(versionCode = 41)
            lastArg<() -> Unit>().invoke()
            ApkInstaller.Result.STARTED
        }
        val result = installApprovedResult(id)
        assertEquals("DEVICE_UPDATE_IDENTITY_MISMATCH", (result.exceptionOrNull() as DeviceFailure).code)
        assertEquals(JsonPrimitive("installation_not_started"), manager.status(id, context, execution)["state"])
        failure("DEVICE_INSTALL_ALREADY_REQUESTED") { manager.install(id, context, execution, check) }
        verify(exactly = 1) { ApkInstaller.install(app, any(), true, any()) }
    }

    @Test
    fun dispatchExceptionIsAnUnknownOutcomeNotAwaitingOrSuccessfulInstallation() = runTest {
        val id = prepare().id()
        every { ApkInstaller.install(app, any(), true, any()) } answers {
            lastArg<() -> Unit>().invoke()
            throw IllegalStateException("simulated dispatch interruption")
        }
        val result = installApprovedResult(id)
        assertTrue(result.exceptionOrNull() is IllegalStateException)
        val status = manager.status(id, context, execution)
        assertEquals(JsonPrimitive("installation_outcome_unknown"), status["state"])
        assertFalse(status.containsKey("success"))
        failure("DEVICE_INSTALL_ALREADY_REQUESTED") { manager.install(id, context, execution, check) }
        verify(exactly = 1) { ApkInstaller.install(app, any(), true, any()) }
    }

    @Test
    fun selectionChangingInsideTheLastInstalledIdentityLookupPreventsDispatch() = runTest {
        val thrown = failDuringLastInstalledIdentityLookup {
            selected.value = WorkspaceRepository.Selection(selected.value.workspace)
        }
        assertTrue(thrown is DeviceFailure)
        assertEquals("DEVICE_INSTALL_EXPIRED", (thrown as DeviceFailure).code)
    }

    @Test
    fun authorityRevokedInsideTheLastInstalledIdentityLookupPreventsDispatch() = runTest {
        val thrown = failDuringLastInstalledIdentityLookup { sourceCurrent = false }
        assertTrue(thrown is ExecutionSourceChangedException)
    }

    @Test
    fun crossingTtlInsideTheLastInstalledIdentityLookupPreventsDispatch() = runTest {
        val thrown = failDuringLastInstalledIdentityLookup {
            ShadowSystemClock.advanceBy(Duration.ofMinutes(15).plusMillis(1))
        }
        assertTrue(thrown is DeviceFailure)
        assertEquals("DEVICE_INSTALL_EXPIRED", (thrown as DeviceFailure).code)
    }

    @Test
    fun noHandlerAfterTheDispatchCallbackIsAnUnknownOutcomeAndCannotBeRetried() = runTest {
        val id = prepare().id()
        every { ApkInstaller.install(app, any(), true, any()) } answers {
            lastArg<() -> Unit>().invoke()
            ApkInstaller.Result.NO_HANDLER
        }
        val result = installApprovedResult(id)
        assertEquals("DEVICE_INSTALL_OUTCOME_UNKNOWN", (result.exceptionOrNull() as DeviceFailure).code)
        val status = manager.status(id, context, execution)
        assertEquals(JsonPrimitive("installation_outcome_unknown"), status["state"])
        assertFalse(status.containsKey("success"))
        assertFalse(status.containsKey("installedByThisRequest"))
        failure("DEVICE_INSTALL_ALREADY_REQUESTED") { manager.install(id, context, execution, check) }
        verify(exactly = 1) { ApkInstaller.install(app, any(), true, any()) }
    }

    @Test
    fun expiredRequestedCopiesAreRemovedAndDoNotPermanentlyConsumeTheInstallBudget() = runTest {
        val id = prepare().id()
        val expired = copies.single()
        installApproved(id)
        ShadowSystemClock.advanceBy(Duration.ofMinutes(15).plusMillis(1))
        val fresh = prepare().id()
        assertNotEquals(id, fresh)
        assertFalse(expired.exists())
        failure("DEVICE_INSTALL_UNKNOWN") { manager.status(id, context, execution) }
        assertEquals(JsonPrimitive("prepared"), manager.status(fresh, context, execution)["state"])
    }

    @Test
    fun startupCleanupOnlyRemovesExpiredRegularFilesWithTheOwnedCacheNameShape() = runTest {
        val cache = File(app.cacheDir, "device-debug-install").apply { mkdirs() }
        val expired = File(cache, "00000000-0000-0000-0000-000000000001.apk").apply {
            writeBytes(byteArrayOf(1))
            setLastModified(System.currentTimeMillis() - Duration.ofMinutes(16).toMillis())
        }
        val fresh = File(cache, "00000000-0000-0000-0000-000000000002.apk").apply { writeBytes(byteArrayOf(2)) }
        val unrelated = File(cache, "unrelated.apk").apply {
            writeBytes(byteArrayOf(3))
            setLastModified(System.currentTimeMillis() - Duration.ofMinutes(16).toMillis())
        }
        DeviceInstallManager(app, reader, packages, sessions, DeviceApproval(permissions), workspaces)
        assertFalse(expired.exists())
        assertTrue(fresh.isFile)
        assertTrue(unrelated.isFile)
    }

    private suspend fun TestScope.failDuringLastInstalledIdentityLookup(changeSource: () -> Unit): Throwable {
        val id = prepare().id()
        var finalLookup = false
        var dispatches = 0
        every { packages.target(target.packageName) } answers {
            if (finalLookup) {
                finalLookup = false
                changeSource()
            }
            installed ?: throw DeviceFailure("DEVICE_APP_NOT_INSTALLED")
        }
        every { ApkInstaller.install(app, any(), true, any()) } answers {
            finalLookup = true
            lastArg<() -> Unit>().invoke()
            dispatches++
            ApkInstaller.Result.STARTED
        }
        val result = installApprovedResult(id)
        assertTrue(result.isFailure)
        assertEquals(0, dispatches)
        assertFalse(finalLookup)
        verify(exactly = 1) { ApkInstaller.install(app, any(), true, any()) }
        return requireNotNull(result.exceptionOrNull())
    }

    private fun apkFixture(): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml").apply { time = 0 })
            zip.write(BinaryXmlFixture.encodedManifest())
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("assets/synthetic-fixture.txt").apply { time = 0 })
            zip.write("fixed APK fixture bytes".toByteArray())
            zip.closeEntry()
        }
        return output.toByteArray()
    }

    private suspend fun prepare(): JsonObject = manager.prepare(path, context, execution, check)

    private suspend fun TestScope.installApproved(id: String): JsonObject = installApprovedResult(id).getOrThrow()

    private suspend fun TestScope.installApprovedResult(id: String): Result<JsonObject> {
        val installation = async { runCatching { manager.install(id, context, execution, check) } }
        runCurrent()
        val request = requireNotNull(permissions.pendingForSession("owner"))
        permissions.resolve(request.id, PermissionChoice.ONCE)
        return installation.await()
    }

    private fun execution(identity: String = "delegation-a") = WorkspaceExecutionContext(
        ExecutionMode.LOCAL_PROOT, identity, mockk(), null, null, workspaceRef = ref, checkSource = check,
    )

    private fun JsonObject.id(): String = getValue("installId").jsonPrimitive.content

    private suspend fun failure(code: String, block: suspend () -> Unit) {
        val thrown = runCatching { block() }.exceptionOrNull()
        assertTrue("Expected $code but was $thrown", thrown is DeviceFailure)
        assertEquals(code, (thrown as DeviceFailure).code)
    }
}
