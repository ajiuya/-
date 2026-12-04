package com.aicode.feature.plugin.presentation

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import androidx.lifecycle.ViewModelStore
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.domain.InstalledPlugin
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginCoreFixtures
import com.aicode.feature.plugin.domain.PluginError
import com.aicode.feature.plugin.domain.PluginErrorCode
import com.aicode.feature.plugin.domain.PluginLoadState
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginOperationResult
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.plugin.domain.PluginStatus
import com.aicode.feature.plugin.domain.PluginWorkspaceTool
import com.aicode.feature.plugin.runtime.PluginActions
import com.aicode.feature.plugin.runtime.PluginHostGateway
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import com.aicode.feature.workspace.domain.model.Workspace
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@OptIn(ExperimentalCoroutinesApi::class)
class PluginProjectToolsPersistenceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val preferences: SharedPreferences get() = context.getSharedPreferences("plugin_project_tools", Context.MODE_PRIVATE)
    private fun repository() = PluginProjectToolsRepository(context)
    private fun manager() = PluginManager(File(temporary.root, "plugins"), File(temporary.root, "registry.json"))

    @Before fun resetPreferences() { preferences.edit().clear().commit() }

    @Test fun initialEmptyAndPreloadRevisionsPreserveTheExistingPathKeyUntilSuccessfulLoad() {
        preferences.edit().putStringSet(PATH_A, setOf(key("keep"), key("removed"))).commit()
        val repository = repository()
        for (snapshot in listOf(PluginSnapshot(), PluginSnapshot(revision = 9))) {
            assertEquals(setOf(key("keep"), key("removed")), repository.reconcile(PATH_A) { snapshot })
            assertEquals(0L, repository.changes.value)
        }
        val loaded = activeSnapshot("keep")
        assertEquals(setOf(key("keep")), repository.reconcile(PATH_A) { loaded })
        assertEquals(setOf(key("keep")), preferences.getStringSet(PATH_A, emptySet()))
        assertEquals(setOf(PATH_A), preferences.all.keys)
        assertEquals(1L, repository.changes.value)
    }

    @Test fun aSuccessfullyLoadedEmptyRegistryRemovesMissingToolsButBlankWorkspaceNeverWrites() {
        val repository = repository()
        repository.set(PATH_A, key("removed"), true)
        val loaded = PluginSnapshot(loadState = PluginLoadState.LOADED)
        assertTrue(repository.reconcile("") { loaded }.isEmpty())
        assertFalse(preferences.contains(""))
        assertEquals(setOf(key("removed")), repository.selected(PATH_A))
        assertTrue(repository.reconcile(PATH_A) { loaded }.isEmpty())
        assertTrue(repository().selected(PATH_A).isEmpty())
    }

    @Test fun corruptRegistryAndItsLaterPublicationsNeverErasePersistedPins() = runBlocking<Unit> {
        val repository = repository()
        repository.set(PATH_A, key("keep"), true)
        val corrupt = File(temporary.root, "registry.json").apply { writeText("{bad registry") }
        val manager = manager()
        manager.ensureLoaded()
        assertEquals(PluginLoadState.FAILED, manager.snapshot.value.loadState)
        assertEquals(setOf(key("keep")), repository.reconcile(PATH_A) { manager.snapshot.value })
        val revision = manager.snapshot.value.revision
        manager.disable(ID)
        assertTrue(manager.snapshot.value.revision > revision)
        assertEquals(setOf(key("keep")), repository.reconcile(PATH_A) { manager.snapshot.value })
        assertEquals(setOf(key("keep")), repository().selected(PATH_A))
        assertEquals("{bad registry", corrupt.readText())
    }

    @Test fun snapshotErrorsRemainNonDestructiveEvenWhenTheLoadStateIsExplicitlyLoaded() {
        val repository = repository()
        repository.set(PATH_A, key("keep"), true)
        val snapshot = PluginSnapshot(revision = 10, errors = listOf(PluginError(PluginErrorCode.REGISTRY_CORRUPT)), loadState = PluginLoadState.LOADED)
        assertEquals(setOf(key("keep")), repository.reconcile(PATH_A) { snapshot })
        assertEquals(setOf(key("keep")), repository().selected(PATH_A))
    }

    @Test fun disableRemovesThePersistedKeyAndReenableOrRestartDoesNotRepinIt() = runBlocking<Unit> {
        val manager = manager()
        installTools(manager, "keep")
        val repository = repository()
        repository.set(PATH_A, key("keep"), true)
        assertEquals(setOf(key("keep")), repository.reconcile(PATH_A) { manager.snapshot.value })
        assertEquals(PluginOperationResult.Success, manager.disable(ID))
        assertTrue(repository.reconcile(PATH_A) { manager.snapshot.value }.isEmpty())
        PluginCoreFixtures.activate(manager)
        assertTrue(repository.reconcile(PATH_A) { manager.snapshot.value }.isEmpty())
        val restarted = manager()
        restarted.ensureLoaded()
        assertTrue(restarted.snapshot.value.plugins.single().isActive)
        assertTrue(repository().reconcile(PATH_A) { restarted.snapshot.value }.isEmpty())
    }

    @Test fun uninstallRemovesOnlyTheCurrentWorkspacesMissingKeysAndPersistsAfterRestart() = runBlocking<Unit> {
        val manager = manager()
        installTools(manager, "keep")
        val repository = repository()
        repository.set(PATH_A, key("keep"), true)
        repository.set(PATH_B, key("keep"), true)
        assertEquals(PluginOperationResult.Success, manager.uninstall(ID))
        assertTrue(repository.reconcile(PATH_A) { manager.snapshot.value }.isEmpty())
        assertTrue(repository().selected(PATH_A).isEmpty())
        assertEquals(setOf(key("keep")), repository().selected(PATH_B))
        val restarted = manager()
        restarted.ensureLoaded()
        assertTrue(repository().reconcile(PATH_A) { restarted.snapshot.value }.isEmpty())
    }

    @Test fun updateDropsRemovedContributionsWithoutResurrectingThemOnLaterPublication() = runBlocking<Unit> {
        val manager = manager()
        installTools(manager, "keep", "removed")
        val repository = repository()
        repository.set(PATH_A, key("keep"), true)
        repository.set(PATH_A, key("removed"), true)
        installTools(manager, "keep", "added")
        assertEquals(setOf(key("keep")), repository.reconcile(PATH_A) { manager.snapshot.value })
        manager.refresh()
        assertEquals(setOf(key("keep")), repository.reconcile(PATH_A) { manager.snapshot.value })
        assertEquals(setOf(key("keep")), repository().selected(PATH_A))
    }

    @Test fun repeatedActivePublicationsAndUserUnpinDoNotRewriteOrRestorePins() {
        val repository = repository()
        repository.set(PATH_A, key("keep"), true)
        val revision = repository.changes.value
        val snapshot = activeSnapshot("keep", "added")
        repeat(3) { index ->
            assertEquals(setOf(key("keep")), repository.reconcile(PATH_A) { snapshot.copy(revision = index.toLong()) })
        }
        assertEquals(revision, repository.changes.value)
        repository.set(PATH_A, key("keep"), false)
        assertTrue(repository.reconcile(PATH_A) { snapshot }.isEmpty())
        assertTrue(repository().selected(PATH_A).isEmpty())
    }

    @Test(timeout = 10_000) fun pinWhileReconciliationWritesCannotLoseTheNewActiveSelection() = runBlocking<Unit> {
        val repository = repository()
        repository.set(PATH_A, key("keep"), true)
        repository.set(PATH_A, key("removed"), true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pinFinished = CountDownLatch(1)
        val snapshot = activeSnapshot("keep", "added")
        val reconcile = async(Dispatchers.IO) {
            repository.reconcile(PATH_A) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                snapshot
            }
        }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        val pin = async(Dispatchers.IO) {
            try { repository.set(PATH_A, key("added"), true) } finally { pinFinished.countDown() }
        }
        try { assertFalse(pinFinished.await(100, TimeUnit.MILLISECONDS)) }
        finally { release.countDown() }
        reconcile.await()
        pin.await()
        assertEquals(setOf(key("keep"), key("added")), repository().selected(PATH_A))
    }

    @Test(timeout = 10_000) fun reconciliationAfterAUserWriteReadsTheNewPreferencesRatherThanAnOldCopy() = runBlocking<Unit> {
        val backing = preferences
        backing.edit().putStringSet(PATH_A, setOf(key("keep"), key("removed"))).commit()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockNextRead = AtomicBoolean(true)
        val proxy = mockk<SharedPreferences>()
        every { proxy.getStringSet(any(), any()) } answers {
            val selected = backing.getStringSet(firstArg(), secondArg<Set<String>?>()?.toMutableSet())?.toMutableSet()
            if (blockNextRead.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            selected
        }
        every { proxy.edit() } answers { backing.edit() }
        val mockedContext = mockk<Context>()
        every { mockedContext.getSharedPreferences("plugin_project_tools", Context.MODE_PRIVATE) } returns proxy
        val repository = PluginProjectToolsRepository(mockedContext)
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]) + Dispatchers.IO)
        try {
            val pin = scope.async(Dispatchers.IO) { repository.set(PATH_A, key("added"), true) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val reconcile = scope.async(Dispatchers.IO) { repository.reconcile(PATH_A) { activeSnapshot("keep", "added") } }
            release.countDown()
            pin.await()
            reconcile.await()
            assertEquals(setOf(key("keep"), key("added")), repository().selected(PATH_A))
        } finally {
            release.countDown()
            withContext(NonCancellable) {
                scope.cancel()
                scope.coroutineContext[Job]!!.join()
                backing.edit().commit()
            }
        }
    }

    @Test fun viewModelReconcilesWithoutAUiSubscriberAndDoesNotApplyAnOldWorkspaceClick() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store = ViewModelStore()
        val snapshots = MutableStateFlow(PluginSnapshot())
        val selections = MutableStateFlow(WorkspaceRepository.Selection(Workspace("A", PATH_A)))
        val manager = mockk<PluginManager>()
        val workspaces = mockk<WorkspaceRepository>()
        every { manager.snapshot } returns snapshots
        coEvery { manager.ensureLoaded() } returns Unit
        every { manager.registerSnapshotListener(any()) } returns AutoCloseable {}
        every { workspaces.selection } returns selections
        val repository = PluginProjectToolsRepository(context, manager, workspaces, backgroundScope)
        repository.set(PATH_A, key("keep"), true)
        repository.set(PATH_A, key("removed"), true)
        repository.set(PATH_B, key("keep"), true)
        repository.set(PATH_B, key("removed"), true)
        try {
            val viewModel = PluginProjectToolsViewModel(manager, workspaces, repository, mockk<PluginHostGateway>(), mockk<PluginActions>())
            store.put("project-tools", viewModel)
            runCurrent()
            assertEquals(setOf(key("keep"), key("removed")), repository.selected(PATH_A))
            snapshots.value = activeSnapshot("keep", "added")
            runCurrent()
            assertEquals(setOf(key("keep")), repository.selected(PATH_A))
            assertEquals(listOf(key("keep"), key("added")), viewModel.state.value.second.map { it.key })
            selections.value = WorkspaceRepository.Selection(Workspace("B", PATH_B))
            viewModel.pin(key("added"), true)
            assertEquals(setOf(key("keep")), repository.selected(PATH_A))
            assertEquals(setOf(key("keep"), key("removed")), repository.selected(PATH_B))
            runCurrent()
            assertEquals(PATH_B, viewModel.state.value.first)
            assertEquals(setOf(key("keep")), repository.selected(PATH_B))
            viewModel.pin(key("added"), true)
            runCurrent()
            assertEquals(setOf(key("keep"), key("added")), viewModel.state.value.third)
            snapshots.value = PluginSnapshot(revision = 2, loadState = PluginLoadState.LOADED)
            viewModel.pin(key("keep"), true)
            runCurrent()
            assertTrue(repository.selected(PATH_B).isEmpty())
            assertEquals(setOf(key("keep")), repository.selected(PATH_A))
            assertTrue(viewModel.state.value.second.isEmpty())
        } finally {
            store.clear()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    @Test fun coldStartWithoutAnyViewModelClearsPinsBeforeAQuickDisableAndReenableCanHideTheTransition() = runTest {
        val original = manager()
        installTools(original, "keep")
        preferences.edit().putStringSet(PATH_A, setOf(key("keep"))).commit()
        val restarted = manager()
        val repository = PluginProjectToolsRepository(context, restarted, workspaces(PATH_A), backgroundScope)
        assertEquals(PluginLoadState.INITIAL, restarted.snapshot.value.loadState)
        assertEquals(setOf(key("keep")), repository.selected(PATH_A))
        restarted.snapshot.first { it.loadState == PluginLoadState.LOADED }
        runCurrent()
        assertEquals(setOf(key("keep")), repository.selected(PATH_A))
        assertEquals(PluginOperationResult.Success, restarted.disable(ID))
        assertTrue(repository.selected(PATH_A).isEmpty())
        PluginCoreFixtures.activate(restarted)
        assertTrue(restarted.snapshot.value.plugins.single().isActive)
        assertTrue(repository.selected(PATH_A).isEmpty())
        runCurrent()
        assertTrue(repository().selected(PATH_A).isEmpty())
    }

    @Test fun updatingAnActivePluginClearsEvenItsSameKeysWhileTheNewVersionWaitsForTrust() = runTest {
        val manager = manager()
        installTools(manager, "keep", "removed")
        preferences.edit().putStringSet(PATH_A, setOf(key("keep"), key("removed"))).commit()
        val repository = PluginProjectToolsRepository(context, manager, workspaces(PATH_A), backgroundScope)
        runCurrent()
        assertEquals(setOf(key("keep"), key("removed")), repository.selected(PATH_A))
        val tools = """"workspaceTools":[{"id":"keep","title":"Keep","pageFile":"keep.html"},{"id":"added","title":"Added","pageFile":"added.html"}]"""
        val manifest = PluginCoreFixtures.manifest(tools, version = "1.1.0")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest, listOf(
            "keep.html" to "<main>Keep</main>".toByteArray(), "added.html" to "<main>Added</main>".toByteArray()
        )))
        val updated = manager.snapshot.value.plugins.single()
        assertEquals("1.1.0", updated.record.version)
        assertFalse(updated.isActive)
        assertTrue(repository.selected(PATH_A).isEmpty())
        PluginCoreFixtures.activate(manager)
        runCurrent()
        assertTrue(repository().selected(PATH_A).isEmpty())
    }

    @Test fun automaticInitialLoadClearsMissingKeysOnlyAfterTheLoadedSnapshotIsPublished() = runTest {
        preferences.edit().putStringSet(PATH_A, setOf(key("removed"))).commit()
        val manager = manager()
        val repository = PluginProjectToolsRepository(context, manager, workspaces(PATH_A), backgroundScope)
        assertEquals(PluginLoadState.INITIAL, manager.snapshot.value.loadState)
        assertEquals(setOf(key("removed")), repository.selected(PATH_A))
        manager.snapshot.first { it.loadState == PluginLoadState.LOADED }
        runCurrent()
        assertEquals(PluginLoadState.LOADED, manager.snapshot.value.loadState)
        assertTrue(manager.snapshot.value.plugins.isEmpty())
        assertTrue(repository.selected(PATH_A).isEmpty())
        assertTrue(repository().selected(PATH_A).isEmpty())
    }

    @Test fun automaticLoadingAndFailurePublicationsPreservePinsUntilARealSuccessfulLoad() = runTest {
        val snapshots = MutableStateFlow(PluginSnapshot())
        val loading = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val manager = mockk<PluginManager>()
        every { manager.snapshot } returns snapshots
        every { manager.registerSnapshotListener(any()) } returns AutoCloseable {}
        coEvery { manager.ensureLoaded() } coAnswers { started.complete(Unit); loading.await() }
        preferences.edit().putStringSet(PATH_A, setOf(key("keep"), key("removed"))).commit()
        val repository = PluginProjectToolsRepository(context, manager, workspaces(PATH_A), backgroundScope)
        runCurrent()
        assertTrue(started.isCompleted)
        assertEquals(setOf(key("keep"), key("removed")), repository.selected(PATH_A))
        snapshots.value = PluginSnapshot(revision = 9)
        runCurrent()
        assertEquals(setOf(key("keep"), key("removed")), repository.selected(PATH_A))
        snapshots.value = PluginSnapshot(revision = 10, errors = listOf(PluginError(PluginErrorCode.REGISTRY_CORRUPT)), loadState = PluginLoadState.FAILED)
        loading.complete(Unit)
        runCurrent()
        assertEquals(setOf(key("keep"), key("removed")), repository.selected(PATH_A))
        snapshots.value = snapshots.value.copy(revision = 11)
        runCurrent()
        assertEquals(setOf(key("keep"), key("removed")), repository.selected(PATH_A))
        snapshots.value = activeSnapshot("keep").copy(revision = 12)
        runCurrent()
        assertEquals(setOf(key("keep")), repository.selected(PATH_A))
        assertEquals(1L, repository.changes.value)
    }

    @Test fun automaticCorruptRegistryHandlingNeverClearsPinsAfterAColdStartOrRepublish() = runTest {
        File(temporary.root, "registry.json").writeText("{bad registry")
        preferences.edit().putStringSet(PATH_A, setOf(key("keep"))).commit()
        val manager = manager()
        val repository = PluginProjectToolsRepository(context, manager, workspaces(PATH_A), backgroundScope)
        manager.snapshot.first { it.loadState == PluginLoadState.FAILED }
        runCurrent()
        assertEquals(PluginLoadState.FAILED, manager.snapshot.value.loadState)
        assertEquals(setOf(key("keep")), repository.selected(PATH_A))
        manager.disable(ID)
        runCurrent()
        assertEquals(setOf(key("keep")), repository().selected(PATH_A))
        assertEquals(0L, repository.changes.value)
    }

    @Test fun automaticWorkspaceChangesCleanOnlyTheCapturedPathWithoutCreatingAToolsViewModel() = runTest {
        val snapshots = MutableStateFlow(PluginSnapshot())
        val selections = MutableStateFlow(WorkspaceRepository.Selection(Workspace("A", PATH_A)))
        val manager = mockk<PluginManager>()
        val workspaces = mockk<WorkspaceRepository>()
        every { manager.snapshot } returns snapshots
        every { manager.registerSnapshotListener(any()) } returns AutoCloseable {}
        coEvery { manager.ensureLoaded() } returns Unit
        every { workspaces.selection } returns selections
        preferences.edit().putStringSet(PATH_A, setOf(key("keep"), key("removed")))
            .putStringSet(PATH_B, setOf(key("keep"), key("removed"))).commit()
        val repository = PluginProjectToolsRepository(context, manager, workspaces, backgroundScope)
        runCurrent()
        selections.value = WorkspaceRepository.Selection(Workspace("B", PATH_B))
        runCurrent()
        snapshots.value = activeSnapshot("keep")
        runCurrent()
        assertEquals(setOf(key("keep"), key("removed")), repository.selected(PATH_A))
        assertEquals(setOf(key("keep")), repository.selected(PATH_B))
        selections.value = WorkspaceRepository.Selection(null)
        snapshots.value = PluginSnapshot(revision = 2, loadState = PluginLoadState.LOADED)
        runCurrent()
        assertEquals(setOf(key("keep")), repository.selected(PATH_B))
        assertFalse(preferences.contains(""))
        selections.value = WorkspaceRepository.Selection(Workspace("A", PATH_A))
        runCurrent()
        assertTrue(repository.selected(PATH_A).isEmpty())
        assertEquals(setOf(key("keep")), repository.selected(PATH_B))
    }

    @Test(timeout = 10_000) fun automaticCollectorAndConcurrentPinPreserveBothActiveKeys() = runBlocking<Unit> {
        val backing = preferences
        backing.edit().putStringSet(PATH_A, setOf(key("keep"), key("removed"))).commit()
        val snapshots = MutableStateFlow(PluginSnapshot())
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pinFinished = CountDownLatch(1)
        val blockLoadedRead = AtomicBoolean(true)
        val proxy = mockk<SharedPreferences>()
        every { proxy.getStringSet(any(), any()) } answers {
            val selected = backing.getStringSet(firstArg(), secondArg<Set<String>?>()?.toMutableSet())?.toMutableSet()
            if (snapshots.value.loadState == PluginLoadState.LOADED && blockLoadedRead.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            selected
        }
        every { proxy.edit() } answers { backing.edit() }
        val mockedContext = mockk<Context>()
        every { mockedContext.getSharedPreferences("plugin_project_tools", Context.MODE_PRIVATE) } returns proxy
        val manager = mockk<PluginManager>()
        every { manager.snapshot } returns snapshots
        every { manager.registerSnapshotListener(any()) } returns AutoCloseable {}
        coEvery { manager.ensureLoaded() } returns Unit
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]) + Dispatchers.IO)
        try {
            val repository = PluginProjectToolsRepository(mockedContext, manager, workspaces(PATH_A), scope)
            snapshots.value = activeSnapshot("keep", "added")
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val pin = scope.async(Dispatchers.IO) {
                try { repository.set(PATH_A, key("added"), true) } finally { pinFinished.countDown() }
            }
            try { assertFalse(pinFinished.await(100, TimeUnit.MILLISECONDS)) }
            finally { release.countDown() }
            pin.await()
            assertEquals(setOf(key("keep"), key("added")), repository.selected(PATH_A))
        } finally {
            release.countDown()
            withContext(NonCancellable) {
                scope.cancel()
                scope.coroutineContext[Job]!!.join()
                backing.edit().commit()
            }
        }
        assertEquals(setOf(key("keep"), key("added")), repository().selected(PATH_A))
    }

    @Test fun cancellingTheRepositoryScopeUnregistersTheSynchronousSnapshotListener() = runTest {
        val manager = manager()
        installTools(manager, "keep")
        preferences.edit().putStringSet(PATH_A, setOf(key("keep"))).commit()
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]) + StandardTestDispatcher(testScheduler))
        val repository: PluginProjectToolsRepository
        try {
            repository = PluginProjectToolsRepository(context, manager, workspaces(PATH_A), scope)
            runCurrent()
        } finally {
            withContext(NonCancellable) {
                scope.cancel()
                runCurrent()
                scope.coroutineContext[Job]!!.join()
            }
        }
        manager.disable(ID)
        assertEquals(setOf(key("keep")), repository.selected(PATH_A))
    }

    @Test fun exactLoadedDisabledPublicationClearsPinsBeforeActiveAndLateCallbacksAfterCloseCannotWrite() = runTest {
        val snapshots = MutableStateFlow(PluginSnapshot())
        lateinit var publication: (PluginSnapshot) -> Unit
        var unregistered = 0
        val manager = mockk<PluginManager>()
        every { manager.snapshot } returns snapshots
        every { manager.registerSnapshotListener(any()) } answers {
            publication = firstArg()
            publication(snapshots.value)
            AutoCloseable { unregistered++ }
        }
        coEvery { manager.ensureLoaded() } returns Unit
        preferences.edit().putStringSet(PATH_A, setOf(key("keep"))).commit()
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext[Job]) + StandardTestDispatcher(testScheduler))
        val repository: PluginProjectToolsRepository
        try {
            repository = PluginProjectToolsRepository(context, manager, workspaces(PATH_A), scope)
            runCurrent()
            val active = activeSnapshot("keep")
            val disabled = active.copy(plugins = active.plugins.map { it.copy(status = PluginStatus.DISABLED) })
            snapshots.value = disabled
            publication(disabled)
            snapshots.value = active.copy(revision = 2)
            publication(snapshots.value)
            assertTrue(repository.selected(PATH_A).isEmpty())
            repository.set(PATH_A, key("keep"), true)
            runCurrent()
            assertEquals(setOf(key("keep")), repository.selected(PATH_A))
        } finally {
            withContext(NonCancellable) {
                scope.cancel()
                runCurrent()
                scope.coroutineContext[Job]!!.join()
            }
        }
        assertEquals(1, unregistered)
        val revision = repository.changes.value
        val late = PluginSnapshot(revision = 3, loadState = PluginLoadState.LOADED)
        snapshots.value = late
        publication(late)
        runCurrent()
        assertEquals(setOf(key("keep")), repository.selected(PATH_A))
        assertEquals(revision, repository.changes.value)
    }

    private fun workspaces(path: String): WorkspaceRepository {
        val selections = MutableStateFlow(WorkspaceRepository.Selection(Workspace("Project", path)))
        return mockk { every { selection } returns selections }
    }

    private suspend fun installTools(manager: PluginManager, vararg ids: String) {
        val tools = ids.joinToString(",") { """{"id":"$it","title":"$it","pageFile":"$it.html"}""" }
        val manifest = PluginCoreFixtures.manifest(""""workspaceTools":[$tools]""")
        PluginCoreFixtures.install(manager, PluginCoreFixtures.archive(manifest, ids.map { "$it.html" to "<main>$it</main>".toByteArray() }))
        PluginCoreFixtures.activate(manager)
    }

    private fun activeSnapshot(vararg ids: String): PluginSnapshot {
        val hash = "a".repeat(64)
        val record = PluginRecord(ID, "1.0.0", true, 1, archiveSha256 = hash, manifestSha256 = hash,
            installRevision = "test-revision", contentHash = hash, fileHashes = emptyMap(), trustHash = hash)
        val tools = ids.map { PluginWorkspaceTool(ID, it, LocalizedText.single(it), LocalizedText.single(""), "tool", "test", "$it.html", temporary.root, "1.0.0") }
        val plugin = InstalledPlugin(record, PluginStatus.ENABLED, PluginCoreFixtures.manifestValue(PluginCoreFixtures.manifest()), PluginContent(workspaceTools = tools))
        return PluginSnapshot(1, listOf(plugin), loadState = PluginLoadState.LOADED)
    }

    companion object {
        private const val ID = "sample.plugin"
        private const val PATH_A = "/workspace/project-a"
        private const val PATH_B = "/workspace/project-b"
        private fun key(id: String) = "$ID:$id"
    }
}
