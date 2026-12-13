package com.aicode.feature.plugin.presentation

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.plugin.data.PluginCapabilityRepository
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.data.PluginStoreSettingsRepository
import com.aicode.feature.plugin.data.index.DownloadedPluginPackage
import com.aicode.feature.plugin.data.index.PluginIndexClient
import com.aicode.feature.plugin.data.index.PluginIndexDocument
import com.aicode.feature.plugin.data.index.PluginIndexSnapshot
import com.aicode.feature.plugin.data.index.PluginIndexPlugin
import com.aicode.feature.plugin.data.index.PluginIndexSource
import com.aicode.feature.plugin.data.index.PluginIndexSourceRepository
import com.aicode.feature.plugin.data.index.PluginReleaseAsset
import com.aicode.feature.plugin.domain.InstalledPlugin
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginCapability
import com.aicode.feature.plugin.domain.PluginCapture
import com.aicode.feature.plugin.domain.PluginCaptureException
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginError
import com.aicode.feature.plugin.domain.PluginErrorCode
import com.aicode.feature.plugin.domain.PluginInstallResult
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginManifest
import com.aicode.feature.plugin.domain.PluginOperationResult
import com.aicode.feature.plugin.overlay.PluginOverlayManager
import com.aicode.feature.plugin.domain.PluginPreview
import com.aicode.feature.plugin.domain.PluginPreviewResult
import com.aicode.feature.plugin.domain.PluginRiskSummary
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.plugin.domain.PluginStatus
import com.aicode.feature.plugin.domain.PluginTrustPreview
import com.aicode.feature.plugin.domain.SemVer
import com.aicode.feature.plugin.runtime.PluginDependencyPreparer
import com.aicode.feature.plugin.runtime.PluginDependencyRequest
import com.aicode.feature.plugin.runtime.PluginDependencyResult
import com.aicode.feature.plugin.runtime.PluginProcessException
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@OptIn(ExperimentalCoroutinesApi::class)
class PluginCenterStateTest {
    @get:Rule val temporary = TemporaryFolder()
    private val viewModels = mutableListOf<ViewModel>()

    @Before fun setup(): Unit {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } just Runs
    }

    @After fun cleanup(): Unit {
        viewModels.forEach { it.viewModelScope.cancel() }
        unmockkObject(FileLogger)
        Dispatchers.resetMain()
    }

    @Test fun downloadFailureIsLocalToItemAndRetryPreservesOtherItemErrors(): Unit = runTest {
        val fixture = StoreFixture()
        val first = item()
        val second = item("test.other")
        coEvery { fixture.client.resolveRelease(any()) } throws IOException("offline")
        fixture.viewModel.download(first)
        val firstFailure = fixture.viewModel.state.awaitValue { it.downloading == null && first.key in it.itemProblems }
        assertEquals("DOWNLOAD_FAILED", firstFailure.itemProblems.getValue(first.key).code)
        assertNull(firstFailure.problem)
        assertNull(firstFailure.sourceProblem)
        assertFalse(second.key in firstFailure.itemProblems)
        fixture.viewModel.download(second)
        fixture.viewModel.state.awaitValue { it.downloading == null && it.itemProblems.size == 2 }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<PluginReleaseAsset>()
        coEvery { fixture.client.resolveRelease(first.plugin) } coAnswers { entered.complete(Unit); release.await() }
        fixture.viewModel.download(first)
        awaitIo { entered.await() }
        assertEquals(first.key, fixture.viewModel.state.value.downloading)
        assertEquals(setOf(second.key), fixture.viewModel.state.value.itemProblems.keys)
        fixture.viewModel.cancelDownload()
        val cancelled = fixture.viewModel.state.awaitValue { it.downloading == null }
        assertEquals(setOf(second.key), cancelled.itemProblems.keys)
        assertFalse(cancelled.installing)
    }

    @Test fun indexFailureIsNotOverwrittenByPackageOrSourceValidationFailure(): Unit = runTest {
        val fixture = StoreFixture(loadSource = false)
        coEvery { fixture.client.fetchIndex(SOURCE, any()) } throws IOException("index unavailable")
        fixture.sourceList.value = listOf(SOURCE)
        val indexFailure = fixture.viewModel.state.awaitValue { !it.loading && it.problem != null }.problem
        assertEquals("INDEX_FAILED", indexFailure?.code)
        coEvery { fixture.client.resolveRelease(any()) } throws IOException("package unavailable")
        fixture.viewModel.download(item())
        fixture.viewModel.state.awaitValue { it.downloading == null && it.itemProblems.isNotEmpty() }
        coEvery { fixture.sources.setCustomSources(any()) } returns Result.failure(IllegalArgumentException("invalid source"))
        coEvery { fixture.settings.setDownloadMirror(any()) } returns Result.success(Unit)
        fixture.viewModel.saveSources("invalid", "")
        val invalid = fixture.viewModel.state.awaitValue { it.sourceProblem != null }
        assertEquals(indexFailure, invalid.problem)
        assertEquals("SOURCE_INVALID", invalid.sourceProblem?.code)
        assertFalse(invalid.sourceSaved)
        assertEquals(setOf(item().key), invalid.itemProblems.keys)
        coEvery { fixture.sources.setCustomSources(any()) } returns Result.success(Unit)
        fixture.viewModel.saveSources("", "")
        val saved = fixture.viewModel.state.awaitValue { it.sourceSaved }
        assertNull(saved.sourceProblem)
        assertEquals(indexFailure, saved.problem)
        assertEquals(invalid.itemProblems, saved.itemProblems)
    }

    @Test fun discoveryReadsCatalogWithoutInstallingUntilTheUserClicks(): Unit = runTest {
        val fixture = StoreFixture()
        fixture.viewModel.state.awaitValue { !it.loading }
        fixture.viewModel.openStore()
        fixture.viewModel.refresh()
        fixture.viewModel.state.awaitValue { !it.loading }
        coVerify(exactly = 0) { fixture.client.resolveRelease(any()) }
        coVerify(exactly = 0) { fixture.manager.installAndEnable(any()) }
        fixture.viewModel.download(item())
        val completed = fixture.viewModel.state.awaitValue { it.installedId == ID && it.downloading == null }
        assertEquals(R.string.plugin_install_enabled, completed.notice)
        coVerify(exactly = 1) { fixture.manager.preview(any(), match { it.sourceId == SOURCE.id }, match {
            it != null && it.id == ID && it.version == "1.0.0" && it.archiveSha256 == HASH
        }) }
        coVerify(exactly = 1) { fixture.manager.installAndEnable("preview-token") }
    }

    @Test fun oneClickInstallsVerifiedBytesOnceAndConsumesOnlyTheCompletionEvent(): Unit = runTest {
        val fixture = StoreFixture()
        val release = CompletableDeferred<PluginInstallResult>()
        coEvery { fixture.manager.installAndEnable("preview-token") } coAnswers { release.await() }
        fixture.viewModel.download(item())
        val committing = fixture.viewModel.state.awaitValue { it.installing }
        assertEquals(item().key, committing.downloading)
        fixture.viewModel.download(item())
        fixture.viewModel.cancelDownload()
        assertEquals(committing, fixture.viewModel.state.value)
        release.complete(PluginInstallResult.Success(enabled()))
        val completed = fixture.viewModel.state.awaitValue { it.installedId == ID && it.downloading == null }
        assertEquals(R.string.plugin_install_enabled, completed.notice)
        assertFalse(completed.installing)
        coVerify(exactly = 1) { fixture.client.download(any(), any()) }
        fixture.viewModel.consumeInstalled()
        assertEquals(completed.copy(installedId = null), fixture.viewModel.state.value)
        coVerify(exactly = 1) { fixture.manager.installAndEnable("preview-token") }
        coVerify(exactly = 1) { fixture.manager.discardPreview("preview-token") }
        coVerify(exactly = 0) { fixture.manager.prepareTrust(any()) }
        coVerify(exactly = 0) { fixture.manager.enable(any(), any()) }
    }

    @Test fun failedStoreInstallTargetsOriginalCardAndNeverPublishesInstalledId(): Unit = runTest {
        val fixture = StoreFixture()
        coEvery { fixture.manager.installAndEnable("preview-token") } returns PluginInstallResult.Failure(listOf(PluginError(PluginErrorCode.CONTENT_CHANGED)))
        fixture.viewModel.download(item())
        val failed = fixture.viewModel.state.awaitValue { it.downloading == null && item().key in it.itemProblems }
        assertEquals(PluginError(PluginErrorCode.CONTENT_CHANGED).toProblem(), failed.itemProblems.getValue(item().key))
        assertNull(failed.problem)
        assertFalse(failed.installing)
        assertNull(failed.installedId)
        assertNull(failed.notice)
        coVerify(exactly = 1) { fixture.manager.discardPreview("preview-token") }
    }

    @Test fun installedButDisabledPackageReportsActivationFailureOnTheOriginalCard(): Unit = runTest {
        val fixture = StoreFixture()
        coEvery { fixture.manager.installAndEnable(any()) } returns PluginInstallResult.Failure(
            listOf(PluginError(PluginErrorCode.STALE_CAPTURE)), installed())
        fixture.viewModel.download(item())
        val result = fixture.viewModel.state.awaitValue { it.downloading == null && item().key in it.itemProblems }
        assertNull(result.installedId)
        assertEquals(R.string.plugin_install_not_enabled, result.notice)
        assertEquals("STALE_CAPTURE", result.itemProblems.getValue(item().key).code)
    }

    @Test fun inFlightDownloadRejectsDuplicatesAndCancellationDoesNotBecomeAnError(): Unit = runTest {
        val fixture = StoreFixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<PluginReleaseAsset>()
        coEvery { fixture.client.resolveRelease(any()) } coAnswers { entered.complete(Unit); release.await() }
        fixture.viewModel.download(item())
        awaitIo { entered.await() }
        fixture.viewModel.download(item())
        fixture.viewModel.download(item("test.other"))
        assertEquals(item().key, fixture.viewModel.state.value.downloading)
        coVerify(exactly = 1) { fixture.client.resolveRelease(any()) }
        fixture.viewModel.cancelDownload()
        val cancelled = fixture.viewModel.state.awaitValue { it.downloading == null }
        assertTrue(cancelled.itemProblems.isEmpty())
        assertNull(cancelled.problem)
        assertFalse(cancelled.installing)
        coVerify(exactly = 0) { fixture.client.download(any(), any()) }
        fixture.viewModel.download(item().copy(compatible = false))
        assertNull(fixture.viewModel.state.value.downloading)
        coVerify(exactly = 1) { fixture.client.resolveRelease(any()) }
    }

    @Test fun nativeManagementChangesOnlyPanelAndDoesNotStartPluginOperations(): Unit = runTest {
        val fixture = NativeFixture()
        fixture.viewModel.select(ID)
        val original = fixture.viewModel.state.value
        for (panel in PluginManagementPanel.entries) {
            fixture.viewModel.showManagement(panel)
            assertEquals(original.copy(managementPanel = panel), fixture.viewModel.state.value)
            fixture.viewModel.dismissManagement()
            assertEquals(original, fixture.viewModel.state.value)
        }
        fixture.viewModel.consumeInstalled()
        assertEquals(original, fixture.viewModel.state.value)
        coVerify(exactly = 0) { fixture.manager.ensureLoaded() }
        coVerify(exactly = 0) { fixture.manager.refresh() }
        coVerify(exactly = 0) { fixture.manager.installAndEnable(any()) }
        coVerify(exactly = 0) { fixture.manager.enable(any(), any()) }
        coVerify(exactly = 0) { fixture.manager.disable(any()) }
        coVerify(exactly = 0) { fixture.manager.uninstall(any(), any()) }
    }

    @Test fun nativeEnableValidatesCurrentContentAndUsesItsExactTokenWithoutADialog(): Unit = runTest {
        val fixture = NativeFixture()
        coEvery { fixture.manager.prepareTrust(ID) } returns trust()
        coEvery { fixture.manager.enable(ID, "trust-token") } returns PluginOperationResult.Success
        fixture.viewModel.enable(ID)
        val completed = fixture.viewModel.state.awaitValue { !it.busy }
        assertNull(completed.trust)
        assertNull(completed.capability)
        assertTrue(completed.problems.isEmpty())
        coVerifyOrder {
            fixture.manager.prepareTrust(ID)
            fixture.manager.enable(ID, "trust-token")
        }
        coVerify(exactly = 1) { fixture.manager.enable(any(), any()) }
    }

    @Test fun nativeAttachRefreshAndSelectionNeverReactivateDisabledOrRestoredPlugins(): Unit = runTest {
        val fixture = NativeFixture()
        val restored = enabled().let { it.copy(record = it.record.copy(id = "test.restored", trustHash = null)) }
        fixture.snapshot.value = PluginSnapshot(plugins = listOf(installed(), restored))
        coEvery { fixture.manager.refresh() } returns Unit
        coEvery { fixture.capabilities.ensureLoaded() } returns Unit
        val owner = Any()
        fixture.viewModel.attach(owner)
        fixture.viewModel.state.awaitValue { !it.busy }
        fixture.viewModel.select(ID)
        fixture.viewModel.showManagement(PluginManagementPanel.PERMISSIONS)
        fixture.viewModel.dismissManagement()
        fixture.viewModel.refresh()
        fixture.viewModel.state.awaitValue { !it.busy }
        fixture.viewModel.detach(owner)
        assertTrue(fixture.viewModel.snapshot.value.plugins.none { it.isActive })
        coVerify(exactly = 0) { fixture.manager.prepareTrust(any()) }
        coVerify(exactly = 0) { fixture.manager.enable(any(), any()) }
        coVerify(exactly = 0) { fixture.dependencies.describe(any()) }
    }

    @Test fun nativeEnablePreservesEveryValidationFailureAndNeverActivates(): Unit = runTest {
        val fixture = NativeFixture()
        for (code in listOf(PluginErrorCode.CONTENT_CHANGED, PluginErrorCode.STALE_CAPTURE,
            PluginErrorCode.REGISTRY_CORRUPT, PluginErrorCode.NOT_INSTALLED)) {
            val error = PluginError(code, "validation-path")
            coEvery { fixture.manager.prepareTrust(ID) } returns trust().copy(errors = listOf(error))
            fixture.viewModel.enable(ID)
            val failed = fixture.viewModel.state.awaitValue { !it.busy }
            assertEquals(listOf(error.toProblem()), failed.problems)
            assertNull(failed.trust)
        }
        coVerify(exactly = 0) { fixture.manager.enable(any(), any()) }
    }

    @Test fun nativeEnableRejectsMissingManifestWrongIdentityAndBlankTokens(): Unit = runTest {
        val fixture = NativeFixture()
        val invalid = listOf(
            trust().copy(id = "test.other") to PluginErrorCode.STALE_CAPTURE,
            trust().copy(manifest = manifest().copy(id = "test.other")) to PluginErrorCode.STALE_CAPTURE,
            trust().copy(manifest = null) to PluginErrorCode.STALE_CAPTURE,
            trust().copy(token = "") to PluginErrorCode.TRUST_REQUIRED
        )
        for ((preview, code) in invalid) {
            coEvery { fixture.manager.prepareTrust(ID) } returns preview
            fixture.viewModel.enable(ID)
            val failed = fixture.viewModel.state.awaitValue { !it.busy }
            assertEquals(listOf(PluginError(code).toProblem()), failed.problems)
            assertNull(failed.trust)
        }
        coVerify(exactly = 0) { fixture.manager.enable(any(), any()) }
    }

    @Test fun nativeEnableReportsTypedAndUnexpectedValidationExceptions(): Unit = runTest {
        val fixture = NativeFixture()
        val error = PluginError(PluginErrorCode.CONTENT_CHANGED, "checksum")
        coEvery { fixture.manager.prepareTrust(ID) } throws PluginCaptureException(error)
        fixture.viewModel.enable(ID)
        assertEquals(listOf(error.toProblem()), fixture.viewModel.state.awaitValue { !it.busy }.problems)
        coEvery { fixture.manager.prepareTrust(ID) } throws IOException("validation unavailable")
        fixture.viewModel.enable(ID)
        assertEquals(listOf(PluginProblem("OPERATION_FAILED", R.string.plugin_error_unexpected)),
            fixture.viewModel.state.awaitValue { !it.busy }.problems)
        coVerify(exactly = 0) { fixture.manager.enable(any(), any()) }
    }

    @Test fun nativeEnablePreservesTokenIdentityAndPersistenceFailures(): Unit = runTest {
        val fixture = NativeFixture()
        coEvery { fixture.manager.prepareTrust(ID) } returns trust()
        for (code in listOf(PluginErrorCode.TRUST_EXPIRED, PluginErrorCode.STALE_CAPTURE,
            PluginErrorCode.CONTENT_CHANGED, PluginErrorCode.STORAGE_FAILED)) {
            val error = PluginError(code)
            coEvery { fixture.manager.enable(ID, "trust-token") } returns PluginOperationResult.Failure(listOf(error))
            fixture.viewModel.enable(ID)
            val failed = fixture.viewModel.state.awaitValue { !it.busy }
            assertEquals(listOf(error.toProblem()), failed.problems)
            assertNull(failed.trust)
        }
        coVerify(exactly = 4) { fixture.manager.enable(ID, "trust-token") }
    }

    @Test fun repeatedEnableClicksCannotCreateConcurrentTrustOrActivationOperations(): Unit = runTest {
        val fixture = NativeFixture()
        val release = CompletableDeferred<PluginTrustPreview>()
        coEvery { fixture.manager.prepareTrust(ID) } coAnswers { release.await() }
        coEvery { fixture.manager.enable(ID, "trust-token") } returns PluginOperationResult.Success
        fixture.viewModel.enable(ID)
        assertTrue(fixture.viewModel.state.value.busy)
        fixture.viewModel.enable(ID)
        fixture.viewModel.enable("test.other")
        coVerify(exactly = 1) { fixture.manager.prepareTrust(ID) }
        release.complete(trust())
        assertTrue(fixture.viewModel.state.awaitValue { !it.busy }.problems.isEmpty())
        coVerify(exactly = 1) { fixture.manager.enable(ID, "trust-token") }
    }

    @Test fun validationReturningAfterDetachCannotEnableThePlugin(): Unit = runTest {
        val fixture = NativeFixture()
        val owner = Any()
        coEvery { fixture.manager.refresh() } returns Unit
        coEvery { fixture.capabilities.ensureLoaded() } returns Unit
        fixture.viewModel.attach(owner)
        fixture.viewModel.state.awaitValue { !it.busy }
        val entered = CompletableDeferred<Continuation<PluginTrustPreview>>()
        coEvery { fixture.manager.prepareTrust(ID) } coAnswers {
            suspendCoroutine { entered.complete(it) }
        }
        fixture.viewModel.enable(ID)
        val continuation = entered.await()
        fixture.viewModel.detach(owner)
        continuation.resume(trust())
        fixture.viewModel.state.awaitValue { !it.busy }
        assertNull(fixture.viewModel.state.value.trust)
        coVerify(exactly = 0) { fixture.manager.enable(any(), any()) }
    }

    @Test fun dependencyClickDescribesConfirmsAndPreparesTheExactCaptureTokenAndInputDigest(): Unit = runTest {
        val fixture = NativeFixture()
        val request = dependencyRequest(fixture.capture)
        coEvery { fixture.dependencies.describe(fixture.capture) } returns request
        every { fixture.dependencies.confirm(request) } returns "dependency-token"
        coEvery { fixture.dependencies.prepareDependencies(fixture.capture, "dependency-token", request.inputDigest) } returns PluginDependencyResult.Ready(HASH)
        fixture.viewModel.describeDependencies(ID)
        val completed = fixture.viewModel.state.awaitValue { !it.busy }
        assertEquals(R.string.plugin_dependencies_ready, completed.notice)
        assertNull(completed.dependency)
        assertTrue(completed.problems.isEmpty())
        coVerifyOrder {
            fixture.dependencies.describe(fixture.capture)
            fixture.dependencies.confirm(request)
            fixture.dependencies.prepareDependencies(fixture.capture, "dependency-token", request.inputDigest)
        }
        coVerify(exactly = 1) { fixture.dependencies.prepareDependencies(any(), any(), any()) }
    }

    @Test fun repeatedDependencyClicksCannotConfirmOrPrepareTwice(): Unit = runTest {
        val fixture = NativeFixture()
        val request = dependencyRequest(fixture.capture)
        val release = CompletableDeferred<PluginDependencyRequest?>()
        coEvery { fixture.dependencies.describe(fixture.capture) } coAnswers { release.await() }
        every { fixture.dependencies.confirm(request) } returns "dependency-token"
        coEvery { fixture.dependencies.prepareDependencies(fixture.capture, "dependency-token", request.inputDigest) } returns PluginDependencyResult.Ready(HASH)
        fixture.viewModel.describeDependencies(ID)
        assertTrue(fixture.viewModel.state.value.busy)
        fixture.viewModel.describeDependencies(ID)
        coVerify(exactly = 1) { fixture.dependencies.describe(fixture.capture) }
        release.complete(request)
        assertEquals(R.string.plugin_dependencies_ready, fixture.viewModel.state.awaitValue { !it.busy }.notice)
        verify(exactly = 1) { fixture.dependencies.confirm(request) }
        coVerify(exactly = 1) { fixture.dependencies.prepareDependencies(any(), any(), any()) }
    }

    @Test fun dependencyDescriptionReturningAfterDetachCannotConfirmATicket(): Unit = runTest {
        val fixture = NativeFixture()
        val owner = Any()
        coEvery { fixture.manager.refresh() } returns Unit
        coEvery { fixture.capabilities.ensureLoaded() } returns Unit
        fixture.viewModel.attach(owner)
        fixture.viewModel.state.awaitValue { !it.busy }
        val entered = CompletableDeferred<Continuation<PluginDependencyRequest?>>()
        coEvery { fixture.dependencies.describe(fixture.capture) } coAnswers {
            suspendCoroutine { entered.complete(it) }
        }
        fixture.viewModel.describeDependencies(ID)
        val continuation = entered.await()
        fixture.viewModel.detach(owner)
        continuation.resume(dependencyRequest(fixture.capture))
        fixture.viewModel.state.awaitValue { !it.busy }
        assertNull(fixture.viewModel.state.value.dependency)
        verify(exactly = 0) { fixture.dependencies.confirm(any()) }
        coVerify(exactly = 0) { fixture.dependencies.prepareDependencies(any(), any(), any()) }
    }

    @Test fun dependencyClickWithoutACaptureOrDeclarationNeverCreatesATicket(): Unit = runTest {
        val fixture = NativeFixture()
        every { fixture.manager.capture(ID) } returns null
        fixture.viewModel.describeDependencies(ID)
        assertEquals(listOf(PluginError(PluginErrorCode.TRUST_REQUIRED).toProblem()),
            fixture.viewModel.state.awaitValue { !it.busy }.problems)
        coVerify(exactly = 0) { fixture.dependencies.describe(any()) }
        every { fixture.manager.capture(ID) } returns fixture.capture
        coEvery { fixture.dependencies.describe(fixture.capture) } returns null
        fixture.viewModel.describeDependencies(ID)
        val completed = fixture.viewModel.state.awaitValue { !it.busy }
        assertNull(completed.dependency)
        assertNull(completed.notice)
        assertTrue(completed.problems.isEmpty())
        verify(exactly = 0) { fixture.dependencies.confirm(any()) }
        coVerify(exactly = 0) { fixture.dependencies.prepareDependencies(any(), any(), any()) }
    }

    @Test fun dependencyDescriptionAndTicketFailuresStopBeforePreparation(): Unit = runTest {
        val fixture = NativeFixture()
        val request = dependencyRequest(fixture.capture)
        val stale = PluginError(PluginErrorCode.CONTENT_CHANGED, "requirements.txt")
        coEvery { fixture.dependencies.describe(fixture.capture) } throws PluginCaptureException(stale)
        fixture.viewModel.describeDependencies(ID)
        assertEquals(listOf(stale.toProblem()), fixture.viewModel.state.awaitValue { !it.busy }.problems)
        verify(exactly = 0) { fixture.dependencies.confirm(any()) }
        coEvery { fixture.dependencies.describe(fixture.capture) } returns request
        every { fixture.dependencies.confirm(request) } throws PluginProcessException("PLUGIN_CONFIRMATION_REQUIRED", "Ticket expired")
        fixture.viewModel.describeDependencies(ID)
        assertEquals(listOf(runtimeProblem("PLUGIN_CONFIRMATION_REQUIRED", "Ticket expired")),
            fixture.viewModel.state.awaitValue { !it.busy }.problems)
        coVerify(exactly = 0) { fixture.dependencies.prepareDependencies(any(), any(), any()) }
    }

    @Test fun dependencyPreparationPreservesDigestTargetCurrentAndCleanupErrors(): Unit = runTest {
        val fixture = NativeFixture()
        val request = dependencyRequest(fixture.capture)
        coEvery { fixture.dependencies.describe(fixture.capture) } returns request
        every { fixture.dependencies.confirm(request) } returns "dependency-token"
        val expected = listOf(
            "PLUGIN_DEPENDENCY_CHANGED" to R.string.plugin_error_dependency_confirmation,
            "PLUGIN_DEPENDENCY_TARGET_CHANGED" to R.string.plugin_error_dependency_confirmation,
            "STALE_CAPTURE" to R.string.plugin_error_context,
            "PLUGIN_CLEANUP_UNKNOWN" to R.string.plugin_error_cleanup_unknown,
            "PLUGIN_RUNTIME_UNAVAILABLE" to R.string.plugin_error_runtime_unavailable,
            "PLUGIN_DEPENDENCY_TOOL" to R.string.plugin_error_dependency_tool,
            "PLUGIN_BUSY" to R.string.plugin_error_busy
        )
        for ((code, messageRes) in expected) {
            coEvery { fixture.dependencies.prepareDependencies(fixture.capture, "dependency-token", request.inputDigest) } returns
                PluginDependencyResult.Failed("Preparation rejected: $code", code)
            fixture.viewModel.describeDependencies(ID)
            val failed = fixture.viewModel.state.awaitValue { !it.busy }
            assertEquals(listOf(PluginProblem(code, messageRes, "Preparation rejected: $code")), failed.problems)
            assertNull(failed.dependency)
            assertNull(failed.notice)
        }
        coVerify(exactly = expected.size) { fixture.dependencies.prepareDependencies(any(), any(), any()) }
    }

    @Test fun missingDependencyRuntimeIsReportedWithoutRetryingOrInstallingARuntime(): Unit = runTest {
        val fixture = NativeFixture()
        val request = dependencyRequest(fixture.capture)
        coEvery { fixture.dependencies.describe(fixture.capture) } returns request
        every { fixture.dependencies.confirm(request) } returns "dependency-token"
        coEvery { fixture.dependencies.prepareDependencies(fixture.capture, "dependency-token", request.inputDigest) } returns
            PluginDependencyResult.MissingRuntime("Install the declared runtime before retrying")
        fixture.viewModel.describeDependencies(ID)
        val failed = fixture.viewModel.state.awaitValue { !it.busy }
        assertEquals(listOf(PluginProblem("PLUGIN_RUNTIME_MISSING", R.string.plugin_error_runtime_missing,
            "Install the declared runtime before retrying")), failed.problems)
        assertNull(failed.dependency)
        assertNull(failed.notice)
        coVerify(exactly = 1) { fixture.dependencies.describe(fixture.capture) }
        coVerify(exactly = 1) { fixture.dependencies.prepareDependencies(any(), any(), any()) }
    }

    @Test fun nativeInstallUsesOnlyTheSelectedTokenAndPublishesAnEnabledNotice(): Unit = runTest {
        val fixture = NativeFixture()
        fixture.viewModel.preview(fixture.uri)
        fixture.viewModel.state.awaitValue { !it.busy && it.preview != null }
        fixture.viewModel.install("wrong-token")
        assertEquals("preview-token", fixture.viewModel.state.value.preview?.token)
        coVerify(exactly = 0) { fixture.manager.installAndEnable(any()) }
        val release = CompletableDeferred<PluginInstallResult>()
        coEvery { fixture.manager.installAndEnable("preview-token") } coAnswers { release.await() }
        fixture.viewModel.install("preview-token")
        assertNull(fixture.viewModel.state.value.preview)
        assertTrue(fixture.viewModel.state.value.busy)
        fixture.viewModel.install("preview-token")
        release.complete(PluginInstallResult.Success(enabled()))
        val completed = fixture.viewModel.state.awaitValue { !it.busy && it.installedId == ID }
        assertEquals(ID, completed.selectedId)
        assertEquals(R.string.plugin_install_enabled, completed.notice)
        assertNull(completed.trust)
        fixture.viewModel.showManagement(PluginManagementPanel.MANAGE)
        val withPanel = fixture.viewModel.state.value
        fixture.viewModel.consumeInstalled()
        assertEquals(withPanel.copy(installedId = null), fixture.viewModel.state.value)
        fixture.viewModel.dismissManagement()
        assertEquals(completed.copy(installedId = null), fixture.viewModel.state.value)
        coVerify(exactly = 1) { fixture.manager.installAndEnable("preview-token") }
        coVerify(exactly = 1) { fixture.manager.discardPreview("preview-token") }
        coVerify(exactly = 0) { fixture.manager.prepareTrust(any()) }
        coVerify(exactly = 0) { fixture.manager.enable(any(), any()) }
    }

    @Test fun nativeRevokeRoutesOnlyOverlayThroughSerializedCleanup(): Unit = runTest {
        val fixture = NativeFixture()
        coEvery { fixture.overlays.revokePermissionAndClosePlugin(ID) } returns PluginOperationResult.Success
        coEvery { fixture.capabilities.revoke(ID, any()) } returns PluginOperationResult.Success
        for (capability in PluginCapability.entries) {
            fixture.viewModel.revokeCapability(ID, capability)
            fixture.viewModel.state.awaitValue { !it.busy }
        }
        coVerify(exactly = 1) { fixture.overlays.revokePermissionAndClosePlugin(ID) }
        coVerify(exactly = 0) { fixture.capabilities.revoke(ID, PluginCapability.OVERLAY) }
        for (capability in PluginCapability.entries.filter { it != PluginCapability.OVERLAY }) {
            coVerify(exactly = 1) { fixture.capabilities.revoke(ID, capability) }
        }
    }

    @Test fun nativeOverlayRevokeReportsPersistenceFailureAfterCleanup(): Unit = runTest {
        val fixture = NativeFixture()
        coEvery { fixture.overlays.revokePermissionAndClosePlugin(ID) } returns
            PluginOperationResult.Failure(listOf(PluginError(PluginErrorCode.STORAGE_FAILED)))
        fixture.viewModel.revokeCapability(ID, PluginCapability.OVERLAY)
        val completed = fixture.viewModel.state.awaitValue { !it.busy }
        assertEquals(listOf(PluginError(PluginErrorCode.STORAGE_FAILED).toProblem()), completed.problems)
        coVerify(exactly = 0) { fixture.capabilities.revoke(any(), any()) }
    }

    private inner class StoreFixture(loadSource: Boolean = true) {
        val client = mockk<PluginIndexClient>()
        val sources = mockk<PluginIndexSourceRepository>()
        val settings = mockk<PluginStoreSettingsRepository>()
        val manager = manager()
        val sourceList = MutableStateFlow(if (loadSource) listOf(SOURCE) else emptyList())
        val preview = preview()
        val viewModel: PluginStoreViewModel

        init {
            every { manager.plugins } returns MutableStateFlow(emptyList())
            every { sources.sources } returns sourceList
            every { settings.downloadMirror } returns MutableStateFlow("")
            coEvery { client.readCachedIndex(any()) } returns null
            coEvery { client.fetchIndex(any(), any()) } returns PluginIndexSnapshot(
                PluginIndexDocument(1, plugins = listOf(item().plugin)), false, System.currentTimeMillis())
            every { client.isCompatible(any()) } returns true
            coEvery { sources.markFetched(any(), any()) } returns Unit
            coEvery { client.resolveRelease(any()) } returns ASSET
            coEvery { client.download(any(), any()) } answers {
                DownloadedPluginPackage(temporary.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }, ASSET, HASH, ASSET.url)
            }
            coEvery { manager.preview(any(), any(), any()) } returns PluginPreviewResult.Success(preview)
            coEvery { manager.installAndEnable("preview-token") } returns PluginInstallResult.Success(enabled())
            viewModel = PluginStoreViewModel(client, sources, settings, manager).also { viewModels += it }
        }
    }

    private inner class NativeFixture {
        val manager = manager()
        val capabilities = mockk<PluginCapabilityRepository>()
        val dependencies = mockk<PluginDependencyPreparer>()
        val overlays = mockk<PluginOverlayManager>()
        val snapshot = MutableStateFlow(PluginSnapshot(plugins = listOf(installed())))
        val capture = enabled().let { PluginCapture(it.record, requireNotNull(it.manifest), it.content, temporary.newFolder(), {}, {}) }
        val uri = Uri.parse("content://plugin-test/archive.zip")
        val viewModel: NativePluginViewModel

        init {
            val resolver = mockk<ContentResolver>()
            val context = mockk<Context>()
            every { capabilities.grants } returns MutableStateFlow(emptyMap())
            every { manager.snapshot } returns snapshot
            every { manager.capture(ID) } returns capture
            every { context.contentResolver } returns resolver
            every { resolver.openInputStream(uri) } answers { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
            coEvery { manager.preview(any(), any(), any()) } returns PluginPreviewResult.Success(preview())
            coEvery { manager.installAndEnable("preview-token") } returns PluginInstallResult.Success(enabled())
            viewModel = NativePluginViewModel(manager, dependencies, mockk(), mockk(), capabilities, mockk(), mockk(), context, overlays)
                .also { viewModels += it }
        }
    }

    private fun manager(): PluginManager = mockk<PluginManager>().also { manager ->
        every { manager.plugins } returns MutableStateFlow(listOf(installed()))
        every { manager.snapshot } returns MutableStateFlow(PluginSnapshot(plugins = listOf(installed())))
        coEvery { manager.ensureLoaded() } returns Unit
        coEvery { manager.discardPreview(any()) } returns Unit
    }

    private suspend fun <T> StateFlow<T>.awaitValue(predicate: (T) -> Boolean): T = awaitIo { first(predicate) }
    private suspend fun <T> awaitIo(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(5_000) { block() } }

    companion object {
        private const val ID = "test.sample"
        private val HASH = "a".repeat(64)
        private val SOURCE = PluginIndexSource("test-source", "Test source", "https://example.invalid/index.json", false)
        private val ASSET = PluginReleaseAsset("1.0.0", "${ID}_1.0.0.zip", "https://example.invalid/archive.zip", 3)
        private fun item(id: String = ID) = PluginStoreItem(
            PluginIndexPlugin(id, LocalizedText.single(id), LocalizedText.single("Plugin description"), "Publisher", "https://github.com/test/plugin", version = "1.0.0"),
            SOURCE, null, false, true
        )
        private fun manifest() = PluginManifest(1, ID, LocalizedText.single("Sample plugin"), SemVer(1, 0, 0),
            "Publisher", "https://github.com/test/plugin", LocalizedText.single("Plugin description"), "MIT", "1.0.0")
        private fun installed() = InstalledPlugin(
            PluginRecord(ID, "1.0.0", false, 1, archiveSha256 = HASH, manifestSha256 = HASH,
                installRevision = "revision-one", contentHash = HASH, fileHashes = emptyMap()),
            PluginStatus.DISABLED, manifest()
        )
        private fun enabled() = installed().let { it.copy(status = PluginStatus.ENABLED, record = it.record.copy(enabled = true, trustHash = HASH)) }
        private fun risks() = PluginRiskSummary(true, false, false, true, false, false, false)
        private fun trust() = PluginTrustPreview("trust-token", ID, "revision-one", HASH, 0, Long.MAX_VALUE, manifest(), risks())
        private fun dependencyRequest(capture: PluginCapture) = PluginDependencyRequest("dependency-request", ID,
            capture.installRevision, capture.activationEpoch, "b".repeat(64), "npm", Long.MAX_VALUE)
        private fun preview() = PluginPreview("preview-token", manifest(), PluginContent(), null, HASH, HASH, HASH, risks(), Long.MAX_VALUE)
    }
}
