package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.feature.apkanalysis.domain.ApkAnalysisProgress
import com.aicode.feature.settings.domain.model.CleanupKind
import com.aicode.feature.settings.domain.model.DeviceSpace
import com.aicode.feature.settings.domain.model.StorageCategory
import com.aicode.feature.settings.domain.model.StorageEntry
import com.aicode.feature.settings.domain.service.StorageUsageScanner
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StorageViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val scanner = mockk<StorageUsageScanner>()
    private val store = ViewModelStore()
    private val initialEntries = listOf(
        StorageEntry(StorageCategory.Caches, 100),
        StorageEntry(StorageCategory.Logs, 200)
    )
    private lateinit var viewModel: StorageViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        every { scanner.deviceSpace() } returns DeviceSpace(1_000, 400)
        every { scanner.scan() } returns flowOf(*initialEntries.toTypedArray())
        viewModel = StorageViewModel(scanner)
        store.put("storage", viewModel)
        settle()
        assertFalse(viewModel.state.value.scanning)
        assertEquals(300L, viewModel.state.value.totalBytes)
    }

    @After
    fun tearDown() {
        store.clear()
        settle()
        Dispatchers.resetMain()
    }

    @Test
    fun successSumsDistinctTargetsAndPreservesFreedBytesThroughRescan() {
        coEvery { scanner.clean(CleanupKind.Caches) } returns 64L
        coEvery { scanner.clean(CleanupKind.Logs) } returns 128L
        val refreshed = StorageEntry(StorageCategory.Caches, 36)
        every { scanner.scan() } returns flowOf(refreshed)
        every { scanner.deviceSpace() } returns DeviceSpace(1_000, 592)

        viewModel.clean(emptyList())
        assertFalse(viewModel.state.value.cleaning)
        viewModel.clean(listOf(CleanupKind.Caches, CleanupKind.Logs, CleanupKind.Caches))

        assertTrue(viewModel.state.value.cleaning)
        assertNull(viewModel.state.value.freedBytes)
        assertNull(viewModel.state.value.error)
        settle()

        assertFalse(viewModel.state.value.cleaning)
        assertFalse(viewModel.state.value.scanning)
        assertEquals(192L, viewModel.state.value.freedBytes)
        assertNull(viewModel.state.value.error)
        assertEquals(mapOf(StorageCategory.Caches to refreshed), viewModel.state.value.entries)
        assertEquals(DeviceSpace(1_000, 592), viewModel.state.value.deviceSpace)
        coVerifyOrder {
            scanner.clean(CleanupKind.Caches)
            scanner.clean(CleanupKind.Logs)
        }
        coVerify(exactly = 1) { scanner.clean(CleanupKind.Caches) }
        coVerify(exactly = 1) { scanner.clean(CleanupKind.Logs) }
        verify(exactly = 2) { scanner.scan() }
    }

    @Test
    fun failureClearsPreviousSuccessAndAllowsRetry() {
        coEvery { scanner.clean(CleanupKind.Caches) } returns 30L
        viewModel.clean(listOf(CleanupKind.Caches))
        settle()
        assertEquals(30L, viewModel.state.value.freedBytes)
        coEvery { scanner.clean(CleanupKind.Caches) } throws IOException("synthetic cleanup failure")

        viewModel.clean(listOf(CleanupKind.Caches))
        assertTrue(viewModel.state.value.cleaning)
        assertNull(viewModel.state.value.freedBytes)
        settle()

        assertFalse(viewModel.state.value.cleaning)
        assertNull(viewModel.state.value.freedBytes)
        assertEquals(R.string.storage_cleanup_failed, viewModel.state.value.error)
        assertEquals(initialEntries.associateBy { it.category }, viewModel.state.value.entries)
        verify(exactly = 2) { scanner.scan() }

        coEvery { scanner.clean(CleanupKind.Caches) } returns 40L
        viewModel.clean(listOf(CleanupKind.Caches))
        assertTrue(viewModel.state.value.cleaning)
        assertNull(viewModel.state.value.error)
        assertNull(viewModel.state.value.freedBytes)
        settle()

        assertEquals(40L, viewModel.state.value.freedBytes)
        assertNull(viewModel.state.value.error)
        assertFalse(viewModel.state.value.cleaning)
        verify(exactly = 3) { scanner.scan() }
    }

    @Test
    fun cancellationDoesNotReportSuccessOrErrorAndCanRetry() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Long>()
        coEvery { scanner.clean(CleanupKind.Logs) } coAnswers {
            entered.complete(Unit)
            release.await()
        }
        viewModel.clean(listOf(CleanupKind.Logs))
        val cleanup = viewModel.viewModelScope.coroutineContext.job.children.single()
        settle()
        assertTrue(entered.isCompleted)
        assertTrue(viewModel.state.value.cleaning)
        cleanup.cancel()
        release.complete(777L)
        settle()

        assertTrue(cleanup.isCancelled)
        assertTrue(cleanup.isCompleted)
        assertFalse(viewModel.state.value.cleaning)
        assertNull(viewModel.state.value.freedBytes)
        assertNull(viewModel.state.value.error)
        verify(exactly = 1) { scanner.scan() }

        coEvery { scanner.clean(CleanupKind.Logs) } returns 88L
        viewModel.clean(listOf(CleanupKind.Logs))
        settle()

        assertEquals(88L, viewModel.state.value.freedBytes)
        assertFalse(viewModel.state.value.cleaning)
        assertNull(viewModel.state.value.error)
        verify(exactly = 2) { scanner.scan() }
    }

    @Test
    fun cleaningFlagPreventsQueuedAndInFlightDuplicateRequests() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Long>()
        coEvery { scanner.clean(CleanupKind.Caches) } coAnswers {
            entered.complete(Unit)
            release.await()
        }
        coEvery { scanner.clean(CleanupKind.Logs) } returns 75L
        val selectedBefore = viewModel.state.value.selectedCleanup

        viewModel.clean(listOf(CleanupKind.Caches))
        viewModel.clean(listOf(CleanupKind.Logs))
        viewModel.toggleCleanup(CleanupKind.Logs)
        assertTrue(viewModel.state.value.cleaning)
        assertEquals(selectedBefore, viewModel.state.value.selectedCleanup)
        settle()
        assertTrue(entered.isCompleted)
        assertNull(viewModel.state.value.freedBytes)

        viewModel.clean(listOf(CleanupKind.Logs))
        settle()
        coVerify(exactly = 1) { scanner.clean(CleanupKind.Caches) }
        coVerify(exactly = 0) { scanner.clean(CleanupKind.Logs) }
        verify(exactly = 1) { scanner.scan() }

        release.complete(25L)
        settle()
        assertEquals(25L, viewModel.state.value.freedBytes)
        assertFalse(viewModel.state.value.cleaning)

        viewModel.clean(listOf(CleanupKind.Logs))
        settle()
        coVerify(exactly = 1) { scanner.clean(CleanupKind.Logs) }
        assertEquals(75L, viewModel.state.value.freedBytes)
        assertFalse(viewModel.state.value.cleaning)
        verify(exactly = 3) { scanner.scan() }
    }

    @Test
    fun partialSuccessFollowedByFailureDoesNotPublishPartialOrTotalBytes() {
        coEvery { scanner.clean(CleanupKind.Caches) } returns 50L
        coEvery { scanner.clean(CleanupKind.Logs) } throws IOException("synthetic second target failure")

        viewModel.clean(listOf(CleanupKind.Caches, CleanupKind.Logs, CleanupKind.ToolOutput))
        settle()

        coVerifyOrder {
            scanner.clean(CleanupKind.Caches)
            scanner.clean(CleanupKind.Logs)
        }
        coVerify(exactly = 0) { scanner.clean(CleanupKind.ToolOutput) }
        assertFalse(viewModel.state.value.cleaning)
        assertNull(viewModel.state.value.freedBytes)
        assertEquals(R.string.storage_cleanup_failed, viewModel.state.value.error)
        assertEquals(initialEntries.associateBy { it.category }, viewModel.state.value.entries)
        verify(exactly = 1) { scanner.scan() }
    }

    @Test
    fun indexRequiresOwnActionAndCannotBeCombinedWithDefaultCleanup() {
        viewModel.cleanApkIndex()
        settle()
        coVerify(exactly = 0) { scanner.cleanApkIndex() }
        val index = StorageEntry(StorageCategory.ApkIndex, 85)
        every { scanner.scan() } returns flowOf(*initialEntries.toTypedArray(), index)
        viewModel.refresh()
        settle()
        assertEquals(385L, viewModel.state.value.totalBytes)
        assertEquals(300L, viewModel.state.value.selectedBytes)

        coEvery { scanner.cleanApkIndex() } throws ApkAnalysisProgress.Busy()
        viewModel.cleanApkIndex()
        settle()
        assertNull(viewModel.state.value.freedBytes)
        assertEquals(R.string.apk_cache_busy, viewModel.state.value.error)
        assertFalse(viewModel.state.value.cleaning)
        assertEquals(index, viewModel.state.value.entries[StorageCategory.ApkIndex])

        coEvery { scanner.cleanApkIndex() } returns 85L
        every { scanner.scan() } returns flowOf(*initialEntries.toTypedArray(), index.copy(bytes = 0L))
        viewModel.cleanApkIndex()
        viewModel.cleanApkIndex()
        viewModel.clean(listOf(CleanupKind.Caches))
        settle()
        coVerify(exactly = 2) { scanner.cleanApkIndex() }
        coVerify(exactly = 0) { scanner.clean(any()) }
        assertNull(viewModel.state.value.error)
        assertEquals(85L, viewModel.state.value.freedBytes)
        assertEquals(300L, viewModel.state.value.totalBytes)
        assertEquals(300L, viewModel.state.value.selectedBytes)
    }

    private fun settle() = dispatcher.scheduler.runCurrent()
}
