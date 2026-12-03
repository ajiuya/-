package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModelStore
import com.aicode.R
import com.aicode.feature.settings.data.remote.SponsorCatalog
import com.aicode.feature.settings.data.remote.SponsorCatalogData
import com.aicode.feature.settings.data.remote.SponsorUser
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SponsorViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() {
        store.clear()
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    @Test
    fun constructionDoesNotPreloadAndFailurePreservesDefaultWithFixedResource() {
        var calls = 0
        val viewModel = SponsorViewModel.create {
            calls++
            Result.failure(IOException("https://user:private@127.0.0.1/private-path"))
        }
        store.put("sponsor", viewModel)
        dispatcher.scheduler.runCurrent()
        assertEquals(0, calls)
        assertEquals(SponsorCatalog.DEFAULT_METHODS, viewModel.uiState.value.methods)
        viewModel.fetchLatest()
        assertTrue(viewModel.uiState.value.isRefreshing)
        dispatcher.scheduler.runCurrent()
        assertEquals(1, calls)
        assertEquals(R.string.sponsor_refresh_failed_short, viewModel.uiState.value.errorMessage)
        assertEquals(SponsorCatalog.DEFAULT_METHODS, viewModel.uiState.value.methods)
        assertFalse(viewModel.uiState.value.isRefreshing)
    }

    @Test
    fun supersededSuccessAndFailureCannotClearNewLoadingOrPublishLateState() {
        for (oldResult in listOf(Result.success(data("old")), Result.failure(IOException("old failure")))) {
            val oldRelease = CompletableDeferred<Unit>()
            val newRelease = CompletableDeferred<Unit>()
            var calls = 0
            val viewModel = SponsorViewModel.create {
                if (++calls == 1) {
                    withContext(NonCancellable) { oldRelease.await(); oldResult }
                } else {
                    newRelease.await()
                    Result.success(data("new"))
                }
            }
            store.put("sponsor", viewModel)
            try {
                viewModel.refresh()
                dispatcher.scheduler.runCurrent()
                viewModel.refresh()
                dispatcher.scheduler.runCurrent()
                oldRelease.complete(Unit)
                dispatcher.scheduler.runCurrent()
                assertTrue(viewModel.uiState.value.isRefreshing)
                assertTrue(viewModel.uiState.value.users.isEmpty())
                assertNull(viewModel.uiState.value.errorMessage)
                newRelease.complete(Unit)
                dispatcher.scheduler.runCurrent()
                assertEquals("new", viewModel.uiState.value.users.single().name)
                assertFalse(viewModel.uiState.value.isRefreshing)
                assertNull(viewModel.uiState.value.errorMessage)
            } finally {
                oldRelease.complete(Unit)
                newRelease.complete(Unit)
                dispatcher.scheduler.runCurrent()
            }
        }
    }

    @Test
    fun oldNetworkReturningAfterNewestSuccessCannotReplaceNewestUsers() {
        val oldRelease = CompletableDeferred<Unit>()
        var calls = 0
        val viewModel = SponsorViewModel.create {
            if (++calls == 1) withContext(NonCancellable) { oldRelease.await(); Result.success(data("old")) }
            else Result.success(data("new"))
        }
        store.put("sponsor", viewModel)
        try {
            viewModel.refresh()
            dispatcher.scheduler.runCurrent()
            viewModel.refresh()
            dispatcher.scheduler.runCurrent()
            assertEquals("new", viewModel.uiState.value.users.single().name)
            oldRelease.complete(Unit)
            dispatcher.scheduler.runCurrent()
            assertEquals("new", viewModel.uiState.value.users.single().name)
            assertFalse(viewModel.uiState.value.isRefreshing)
        } finally {
            oldRelease.complete(Unit)
            dispatcher.scheduler.runCurrent()
        }
    }

    @Test
    fun replacementActuallyCancelsOldWorkAndRefreshFailureKeepsVisibleUsers() {
        val cancelled = CompletableDeferred<Unit>()
        val blocked = CompletableDeferred<Unit>()
        var calls = 0
        val viewModel = SponsorViewModel.create {
            when (++calls) {
                1 -> Result.success(data("retained"))
                2 -> try {
                    blocked.await()
                    Result.success(data("unexpected"))
                } catch (error: CancellationException) {
                    cancelled.complete(Unit)
                    throw error
                }
                else -> Result.failure(IOException("private network failure"))
            }
        }
        store.put("sponsor", viewModel)
        viewModel.fetchLatest()
        dispatcher.scheduler.runCurrent()
        viewModel.refresh()
        dispatcher.scheduler.runCurrent()
        assertEquals("retained", viewModel.uiState.value.users.single().name)
        viewModel.refresh()
        dispatcher.scheduler.runCurrent()
        assertTrue(cancelled.isCompleted)
        assertEquals("retained", viewModel.uiState.value.users.single().name)
        assertEquals(R.string.sponsor_refresh_failed_short, viewModel.uiState.value.errorMessage)
        assertFalse(viewModel.uiState.value.isRefreshing)
    }

    private fun data(name: String) = SponsorCatalogData(SponsorCatalog.DEFAULT_METHODS, listOf(SponsorUser(name)))
}
