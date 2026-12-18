package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModelStore
import com.aicode.R
import com.aicode.feature.agent.domain.container.MobileBuildConfigurator
import com.aicode.feature.agent.domain.container.MobileBuildInitScriptConflict
import com.aicode.feature.settings.data.repository.MobileBuildSettingsRepository
import com.aicode.feature.settings.domain.model.MobileBuildSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MobileBuildSettingsViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val repository = mockk<MobileBuildSettingsRepository>()
    private val configurator = mockk<MobileBuildConfigurator>()
    private val defaults = MobileBuildSettings(
        enabled = false,
        gradleHeapMb = 3072,
        daemonEnabled = false,
        parallelEnabled = false,
        maxWorkers = 1,
        testHeapMb = 3072,
        kotlinIncrementalEnabled = false,
        configurationCacheEnabled = false,
        testMaxParallelForks = 1
    )
    private val current = MutableStateFlow(defaults)
    private val store = ViewModelStore()
    private lateinit var viewModel: MobileBuildSettingsViewModel

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { repository.settings } returns current
        successfulUpdates()
        viewModel = MobileBuildSettingsViewModel(repository, configurator)
        store.put("mobile-build", viewModel)
    }

    @After fun tearDown() {
        store.clear()
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test fun settingsExposeTheRepositoryFlowAndTurningOffKeepsEveryOption() {
        val selected = options().copy(enabled = true)
        current.value = selected
        assertSame(current, viewModel.settings)
        viewModel.setEnabled(false)
        assertTrue(viewModel.saving.value)
        settle()
        assertEquals(selected.copy(enabled = false), viewModel.settings.value)
        assertFalse(viewModel.saving.value)
        assertNull(viewModel.error.value)
        assertEquals(0L, viewModel.optionsSavedVersion.value)
        viewModel.setEnabled(true)
        settle()
        assertEquals(selected, viewModel.settings.value)
        assertEquals(0L, viewModel.optionsSavedVersion.value)
    }

    @Test fun optionsAreCopiedOntoTheLatestEnabledValueInsideTheTransform() {
        val staleOptions = options().copy(enabled = false)
        viewModel.saveOptions(staleOptions)
        current.value = current.value.copy(enabled = true)
        settle()
        assertEquals(staleOptions.copy(enabled = true), viewModel.settings.value)
        assertEquals(1L, viewModel.optionsSavedVersion.value)

        viewModel.saveOptions(staleOptions.copy(enabled = true, testHeapMb = 2048))
        current.value = current.value.copy(enabled = false)
        settle()
        assertEquals(staleOptions.copy(enabled = false, testHeapMb = 2048), viewModel.settings.value)
        assertEquals(2L, viewModel.optionsSavedVersion.value)
    }

    @Test fun failedOptionsSaveKeepsSettingsAndPublishesOnlyALocalizedErrorUntilRetry() {
        val initial = current.value
        coEvery { configurator.update(any()) } throws IOException("credential=do-not-display")
        viewModel.saveOptions(options())
        assertTrue(viewModel.saving.value)
        settle()
        assertEquals(initial, viewModel.settings.value)
        assertEquals(R.string.mobile_build_save_failed, viewModel.error.value)
        assertFalse(viewModel.saving.value)
        assertEquals(0L, viewModel.optionsSavedVersion.value)
        assertFalse(viewModel.error.value.toString().contains("do-not-display"))

        successfulUpdates()
        viewModel.saveOptions(options())
        assertNull(viewModel.error.value)
        assertTrue(viewModel.saving.value)
        settle()
        assertEquals(options(), viewModel.settings.value)
        assertNull(viewModel.error.value)
        assertFalse(viewModel.saving.value)
        assertEquals(1L, viewModel.optionsSavedVersion.value)
    }

    @Test fun deferredSaveShowsPendingAndAnInitConflictNeverSignalsASuccessfulRetry() {
        current.value = defaults.copy(enabled = true)
        coEvery { configurator.update(any()) } coAnswers {
            current.value = firstArg<(MobileBuildSettings) -> MobileBuildSettings>()(current.value)
            MobileBuildConfigurator.UpdateResult.CHROOT_PENDING
        }
        viewModel.saveOptions(options())
        settle()
        assertEquals(options().copy(enabled = true), current.value)
        assertEquals(R.string.mobile_build_chroot_pending, viewModel.error.value)
        assertEquals(1L, viewModel.optionsSavedVersion.value)

        coEvery { configurator.update(any()) } throws MobileBuildInitScriptConflict()
        viewModel.saveOptions(defaults)
        settle()
        assertEquals(R.string.mobile_build_init_conflict, viewModel.error.value)
        assertEquals(options().copy(enabled = true), current.value)
        assertEquals(1L, viewModel.optionsSavedVersion.value)
        successfulUpdates()
        viewModel.saveOptions(defaults)
        settle()
        assertNull(viewModel.error.value)
        assertEquals(2L, viewModel.optionsSavedVersion.value)
    }

    @Test fun saveVersionsBelongToOneViewModelAndOnlyAdvanceWithTheSuccessfulRetry() {
        val owner = viewModel.optionsSaveOwnerId
        val replacement = MobileBuildSettingsViewModel(repository, configurator)
        store.put("replacement", replacement)
        assertNotEquals(owner, replacement.optionsSaveOwnerId)
        coEvery { configurator.update(any()) } throws MobileBuildInitScriptConflict()
        viewModel.saveOptions(options())
        settle()
        assertEquals(R.string.mobile_build_init_conflict, viewModel.error.value)
        assertEquals(0L, viewModel.optionsSavedVersion.value)
        assertEquals(defaults, current.value)

        successfulUpdates()
        val revised = options().copy(testHeapMb = 4608, maxWorkers = 4)
        viewModel.saveOptions(revised)
        settle()
        assertEquals(revised, current.value)
        assertNull(viewModel.error.value)
        assertEquals(owner, viewModel.optionsSaveOwnerId)
        assertEquals(1L, viewModel.optionsSavedVersion.value)
        assertEquals(0L, replacement.optionsSavedVersion.value)
    }

    @Test fun failedEnableDoesNotOptimisticallyFlipTheSwitchOrSignalASavedOptionsPanel() {
        coEvery { configurator.update(any()) } throws IOException("private transport detail")
        viewModel.setEnabled(true)
        settle()
        assertFalse(viewModel.settings.value.enabled)
        assertFalse(viewModel.saving.value)
        assertEquals(R.string.mobile_build_save_failed, viewModel.error.value)
        assertEquals(0L, viewModel.optionsSavedVersion.value)
        viewModel.clearError()
        assertNull(viewModel.error.value)
    }

    @Test fun rapidRequestsAreRejectedBeforeTheFirstCoroutineEvenStarts() {
        val finish = CompletableDeferred<Unit>()
        coEvery { configurator.update(any()) } coAnswers {
            val transform = firstArg<(MobileBuildSettings) -> MobileBuildSettings>()
            finish.await()
            current.value = transform(current.value)
            MobileBuildConfigurator.UpdateResult.SAVED
        }
        viewModel.setEnabled(true)
        viewModel.setEnabled(false)
        viewModel.saveOptions(options())
        assertTrue(viewModel.saving.value)
        settle()
        coVerify(exactly = 1) { configurator.update(any()) }
        viewModel.setEnabled(false)
        viewModel.saveOptions(options())
        settle()
        coVerify(exactly = 1) { configurator.update(any()) }
        assertEquals(defaults, current.value)

        finish.complete(Unit)
        settle()
        assertFalse(viewModel.saving.value)
        assertEquals(defaults.copy(enabled = true), current.value)
        assertEquals(0L, viewModel.optionsSavedVersion.value)

        viewModel.saveOptions(options())
        settle()
        coVerify(exactly = 2) { configurator.update(any()) }
        assertEquals(options().copy(enabled = true), current.value)
        assertEquals(1L, viewModel.optionsSavedVersion.value)
    }

    @Test fun cancellationReleasesSavingWithoutReportingSuccess() {
        coEvery { configurator.update(any()) } throws CancellationException("cancelled")
        viewModel.saveOptions(options())
        settle()
        assertFalse(viewModel.saving.value)
        assertNull(viewModel.error.value)
        assertEquals(defaults, current.value)
        assertEquals(0L, viewModel.optionsSavedVersion.value)
    }

    private fun successfulUpdates() {
        coEvery { configurator.update(any()) } coAnswers {
            val transform = firstArg<(MobileBuildSettings) -> MobileBuildSettings>()
            current.value = transform(current.value)
            MobileBuildConfigurator.UpdateResult.SAVED
        }
    }

    private fun settle() = dispatcher.scheduler.runCurrent()

    private fun options() = MobileBuildSettings(
        gradleHeapMb = 2560,
        daemonEnabled = true,
        parallelEnabled = true,
        maxWorkers = 3,
        testHeapMb = 4096,
        kotlinIncrementalEnabled = true,
        configurationCacheEnabled = true,
        testMaxParallelForks = 2
    )
}
