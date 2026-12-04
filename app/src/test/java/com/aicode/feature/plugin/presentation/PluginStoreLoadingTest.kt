package com.aicode.feature.plugin.presentation

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.plugin.data.PluginRecord
import com.aicode.feature.plugin.data.PluginStoreSettingsRepository
import com.aicode.feature.plugin.data.index.DownloadedPluginPackage
import com.aicode.feature.plugin.data.index.NoMatchingReleaseException
import com.aicode.feature.plugin.data.index.PluginIndexClient
import com.aicode.feature.plugin.data.index.PluginIndexDocument
import com.aicode.feature.plugin.data.index.PluginIndexPlugin
import com.aicode.feature.plugin.data.index.PluginIndexSnapshot
import com.aicode.feature.plugin.data.index.PluginIndexSource
import com.aicode.feature.plugin.data.index.PluginIndexSourceRepository
import com.aicode.feature.plugin.data.index.PluginReleaseAsset
import com.aicode.feature.plugin.domain.InstalledPlugin
import com.aicode.feature.plugin.domain.LocalizedText
import com.aicode.feature.plugin.domain.PluginContent
import com.aicode.feature.plugin.domain.PluginInstallResult
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginManifest
import com.aicode.feature.plugin.domain.PluginPreview
import com.aicode.feature.plugin.domain.PluginPreviewResult
import com.aicode.feature.plugin.domain.PluginRiskSummary
import com.aicode.feature.plugin.domain.PluginStatus
import com.aicode.feature.plugin.domain.SemVer
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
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
import org.junit.Assert.assertSame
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
class PluginStoreLoadingTest {
    @get:Rule val temporary = TemporaryFolder()
    private val fixtures = mutableListOf<StoreFixture>()

    @Before fun setup(): Unit {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } just Runs
    }

    @After fun cleanup(): Unit {
        fixtures.forEach { it.releaseAll() }
        fixtures.forEach { it.cancelScope() }
        unmockkObject(FileLogger)
        Dispatchers.resetMain()
    }

    @Test fun cachedItemsArePublishedWhileTheNetworkFetchIsStillSuspended(): Unit = runTest {
        withStore {
            val cached = snapshot(plugin("test.cached"), stale = true)
            val remote = snapshot(plugin("test.remote"))
            val fetchEntered = CompletableDeferred<Unit>()
            val release = gate()
            coEvery { client.readCachedIndex(SOURCE) } returns cached
            coEvery { client.fetchIndex(SOURCE, false) } coAnswers {
                fetchEntered.complete(Unit)
                release.await()
                remote
            }
            start()
            awaitIo { fetchEntered.await() }
            val visible = viewModel.state.value
            assertTrue(visible.loading)
            assertEquals(listOf("test.cached"), visible.items.map { it.plugin.id })
            assertTrue(visible.items.single().stale)
            assertNull(visible.problem)
            coVerify(exactly = 0) { sources.markFetched(any(), any()) }
            release.complete(Unit)
            val refreshed = viewModel.state.awaitValue { !it.loading }
            assertEquals(listOf("test.remote"), refreshed.items.map { it.plugin.id })
            assertFalse(refreshed.items.single().stale)
            coVerify(exactly = 1) { client.readCachedIndex(SOURCE) }
            coVerify(exactly = 1) { client.fetchIndex(SOURCE, false) }
            coVerify(exactly = 1) { sources.markFetched(SOURCE.id, remote.fetchedAt) }
        }
    }

    @Test fun reopeningAStoreWithFreshCachedDataDoesNotFetchAgain(): Unit = runTest {
        withStore {
            val cached = snapshot()
            coEvery { client.readCachedIndex(SOURCE) } returns cached
            coEvery { client.fetchIndex(SOURCE, false) } returns cached
            ready()
            val settled = viewModel.state.value
            repeat(3) { viewModel.openStore() }
            assertEquals(settled, viewModel.state.value)
            coVerify(exactly = 1) { client.readCachedIndex(SOURCE) }
            coVerify(exactly = 1) { client.fetchIndex(SOURCE, false) }
            coVerify(exactly = 0) { client.fetchIndex(SOURCE, true) }
        }
    }

    @Test fun failedForcedRefreshRetainsCachedCardsAndPublishesAnIndexError(): Unit = runTest {
        withStore {
            val cached = snapshot()
            val fetchEntered = CompletableDeferred<Unit>()
            val release = gate()
            coEvery { client.readCachedIndex(SOURCE) } returns cached
            coEvery { client.fetchIndex(SOURCE, false) } returns cached
            coEvery { client.fetchIndex(SOURCE, true) } coAnswers {
                fetchEntered.complete(Unit)
                release.await()
                throw IOException("forced refresh unavailable")
            }
            ready()
            val original = viewModel.state.value.items.single()
            viewModel.refresh()
            awaitIo { fetchEntered.await() }
            assertTrue(viewModel.state.value.loading)
            assertEquals(original, viewModel.state.value.items.single())
            release.complete(Unit)
            val failed = viewModel.state.awaitValue { !it.loading && it.problem != null }
            assertEquals(original.copy(stale = true), failed.items.single())
            assertEquals("INDEX_FAILED", failed.problem?.code)
            assertEquals(1L, failed.logoRefreshVersion)
            assertTrue(failed.itemProblems.isEmpty())
            coVerify(exactly = 1) { client.fetchIndex(SOURCE, true) }
        }
    }

    @Test fun changingTheSourceUrlClearsPreviewRejectsOldCardsAndCancelsDownloads(): Unit = runTest {
        withStore {
            ready()
            val originalItem = viewModel.state.value.items.single()
            viewModel.download(originalItem)
            viewModel.state.awaitValue { it.preview != null && it.downloading == null }
            val replacement = SOURCE.copy(indexUrl = "https://replacement.invalid/index.json")
            sourceList.value = listOf(replacement)
            val replaced = viewModel.state.awaitValue {
                !it.loading && it.items.singleOrNull()?.source == replacement
            }
            assertNull(replaced.preview)
            assertNull(replaced.previewKey)
            discarded.awaitValue { TOKEN in it }
            viewModel.download(originalItem)
            assertNull(viewModel.state.value.downloading)
            coVerify(exactly = 1) { client.resolveRelease(any()) }
            coVerify(exactly = 1) { client.download(any(), any()) }

            val lateRelease = lateReply(ASSET)
            coEvery { client.resolveRelease(any()) } coAnswers { lateRelease.await() }
            viewModel.download(replaced.items.single())
            val oldJob = awaitIo { lateRelease.entered.await() }
            sourceList.value = listOf(SOURCE)
            val restored = viewModel.state.awaitValue {
                !it.loading && it.items.singleOrNull()?.source == SOURCE && it.downloading == null
            }
            assertNull(restored.downloadProgress)
            lateRelease.release()
            awaitIo { oldJob.join() }
            assertNull(viewModel.state.value.preview)
            assertTrue(viewModel.state.value.itemProblems.isEmpty())
            coVerify(exactly = 1) { client.download(any(), any()) }
            coVerify(exactly = 1) { manager.discardPreview(TOKEN) }
        }
    }

    @Test fun anOldIndexResponseCannotReplaceTheLatestResultAfterASourceAbaChange(): Unit = runTest {
        withStore {
            val fetchedAt = System.currentTimeMillis()
            val obsolete = snapshot(plugin("test.obsolete"), fetchedAt = fetchedAt - 120_000)
            val latest = snapshot(plugin("test.latest"), fetchedAt = fetchedAt)
            val middleSource = SOURCE.copy(indexUrl = "https://middle.invalid/index.json")
            val middle = snapshot(plugin("test.middle"), fetchedAt = fetchedAt - 60_000)
            val oldResponse = lateReply(obsolete)
            val originalFetches = AtomicInteger()
            coEvery { client.fetchIndex(any(), any()) } coAnswers {
                when (firstArg<PluginIndexSource>()) {
                    SOURCE -> if (originalFetches.incrementAndGet() == 1) oldResponse.await() else latest
                    middleSource -> middle
                    else -> error("unexpected source")
                }
            }
            start()
            val oldJob = awaitIo { oldResponse.entered.await() }
            sourceList.value = listOf(middleSource)
            viewModel.state.awaitValue { !it.loading && it.items.singleOrNull()?.plugin?.id == "test.middle" }
            sourceList.value = listOf(SOURCE)
            val settled = viewModel.state.awaitValue { !it.loading && it.items.singleOrNull()?.plugin?.id == "test.latest" }
            oldResponse.release()
            awaitIo { oldJob.join() }
            assertEquals(settled, viewModel.state.value)
            coVerify(exactly = 2) { client.fetchIndex(SOURCE, false) }
            coVerify(exactly = 0) { sources.markFetched(SOURCE.id, obsolete.fetchedAt) }
            coVerify(exactly = 1) { sources.markFetched(middleSource.id, middle.fetchedAt) }
            coVerify(exactly = 1) { sources.markFetched(SOURCE.id, latest.fetchedAt) }
        }
    }

    @Test fun oldProgressErrorsAndFinallyCannotClearANewDownloadWithTheSameKey(): Unit = runTest {
        withStore {
            val oldCallback = CompletableDeferred<(Long, Long) -> Unit>()
            val newCallback = CompletableDeferred<(Long, Long) -> Unit>()
            val newJob = CompletableDeferred<Job>()
            val oldResponse = lateReply(Unit)
            val newRelease = gate()
            val attempts = AtomicInteger()
            coEvery { client.download(any(), any()) } coAnswers {
                val progress = secondArg<(Long, Long) -> Unit>()
                if (attempts.incrementAndGet() == 1) {
                    oldCallback.complete(progress)
                    oldResponse.await()
                    throw IOException("obsolete transfer failed")
                } else {
                    newJob.complete(currentCoroutineContext().job)
                    newCallback.complete(progress)
                    newRelease.await()
                    downloadedPackage()
                }
            }
            ready()
            val item = viewModel.state.value.items.single()
            viewModel.download(item)
            val reportOld = awaitIo { oldCallback.await() }
            val oldJob = awaitIo { oldResponse.entered.await() }
            reportOld(10, 100)
            assertEquals(0.1f, viewModel.state.value.downloadProgress!!, 0.0001f)
            viewModel.cancelDownload()
            assertNull(viewModel.state.value.downloading)
            assertNull(viewModel.state.value.downloadProgress)

            viewModel.download(item)
            val reportNew = awaitIo { newCallback.await() }
            val activeJob = awaitIo { newJob.await() }
            reportNew(50, 100)
            reportOld(100, 100)
            assertEquals(0.5f, viewModel.state.value.downloadProgress!!, 0.0001f)
            oldResponse.release()
            awaitIo { oldJob.join() }
            assertEquals(item.key, viewModel.state.value.downloading)
            assertEquals(0.5f, viewModel.state.value.downloadProgress!!, 0.0001f)
            assertNull(viewModel.state.value.preview)
            assertTrue(viewModel.state.value.itemProblems.isEmpty())
            viewModel.download(item)
            coVerify(exactly = 2) { client.download(any(), any()) }
            viewModel.cancelDownload()
            assertTrue("new download must be cancelled before its gate is released", activeJob.isCancelled)
            assertNull(viewModel.state.value.downloading)
            assertNull(viewModel.state.value.downloadProgress)
            newRelease.complete(Unit)
            awaitIo { activeJob.join() }
            assertNull(viewModel.state.value.preview)
            coVerify(exactly = 0) { manager.preview(any(), any(), any()) }
        }
    }

    @Test fun aPreviewReturningAfterCancellationIsDiscardedByItsExactToken(): Unit = runTest {
        withStore {
            val abandoned = preview("abandoned-token")
            val latePreview = lateReply<PluginPreviewResult>(PluginPreviewResult.Success(abandoned))
            coEvery { manager.preview(any(), any(), any()) } coAnswers { latePreview.await() }
            ready()
            viewModel.download(viewModel.state.value.items.single())
            val oldJob = awaitIo { latePreview.entered.await() }
            viewModel.cancelDownload()
            assertNull(viewModel.state.value.downloading)
            latePreview.release()
            awaitIo { oldJob.join() }
            assertEquals(setOf(abandoned.token), discarded.value)
            assertNull(viewModel.state.value.preview)
            assertNull(viewModel.state.value.previewKey)
            assertNull(viewModel.state.value.downloadProgress)
            assertTrue(viewModel.state.value.itemProblems.isEmpty())
            coVerify(exactly = 1) { manager.discardPreview(abandoned.token) }
            coVerify(exactly = 0) { manager.discardPreview(TOKEN) }
            coVerify(exactly = 0) { manager.install(any()) }
        }
    }

    @Test fun progressIsPublishedClampedAndResetWhenThePreviewIsReady(): Unit = runTest {
        withStore {
            val callback = CompletableDeferred<(Long, Long) -> Unit>()
            val release = gate()
            val archive = downloadedPackage()
            coEvery { client.download(any(), any()) } coAnswers {
                callback.complete(secondArg<(Long, Long) -> Unit>())
                release.await()
                archive
            }
            ready()
            val item = viewModel.state.value.items.single()
            viewModel.download(item)
            val report = awaitIo { callback.await() }
            assertEquals(item.key, viewModel.state.value.downloading)
            assertNull(viewModel.state.value.downloadProgress)
            for ((downloaded, total, expected) in listOf(
                Triple(0L, 100L, 0f), Triple(25L, 100L, 0.25f),
                Triple(150L, 100L, 1f), Triple(-1L, 100L, 0f), Triple(1L, 0L, 1f)
            )) {
                report(downloaded, total)
                assertEquals(expected, viewModel.state.value.downloadProgress!!, 0.0001f)
            }
            release.complete(Unit)
            val completed = viewModel.state.awaitValue { it.preview != null && it.downloading == null }
            assertNull(completed.downloadProgress)
            assertEquals(TOKEN, completed.preview?.preview?.token)
            assertEquals(item.key, completed.previewKey)
            assertFalse(archive.file.exists())
            coVerify(exactly = 1) { manager.preview(any(), match { it.sourceId == SOURCE.id }, match {
                it != null && it.id == ID && it.version == ASSET.version && it.archiveSha256 == HASH
            }) }
        }
    }

    @Test fun installationRequiresTheSameTokenAndRepositoryAndNeverEnablesThePlugin(): Unit = runTest {
        withStore {
            val installEntered = CompletableDeferred<Unit>()
            val release = gate()
            coEvery { manager.install(TOKEN) } coAnswers {
                installEntered.complete(Unit)
                release.await()
                PluginInstallResult.Success(installed())
            }
            ready()
            viewModel.download(viewModel.state.value.items.single())
            val staged = viewModel.state.awaitValue { it.preview != null && it.downloading == null }
            for (confirmation in listOf("", " ", "other/plugin", "test/other", "http://github.com/test/plugin")) {
                viewModel.install(TOKEN, confirmation)
                assertEquals(staged, viewModel.state.value)
            }
            viewModel.install("wrong-token", "test/plugin")
            assertEquals(staged, viewModel.state.value)
            coVerify(exactly = 0) { manager.install(any()) }
            viewModel.install(TOKEN, "TEST/PLUGIN")
            awaitIo { installEntered.await() }
            assertNull(viewModel.state.value.preview)
            assertEquals(staged.previewKey, viewModel.state.value.downloading)
            viewModel.install(TOKEN, "test/plugin")
            release.complete(Unit)
            val completed = viewModel.state.awaitValue { it.installedId == ID && it.downloading == null }
            assertNull(completed.previewKey)
            assertEquals(R.string.plugin_install_disabled, completed.notice)
            coVerify(exactly = 1) { manager.install(TOKEN) }
            coVerify(exactly = 1) { manager.discardPreview(TOKEN) }
            coVerify(exactly = 0) { manager.enable(any(), any()) }
            coVerify(exactly = 0) { manager.prepareTrust(any()) }
        }
    }

    @Test fun aDismissedTokenCannotInstallTheNextPreviewOfTheSameItem(): Unit = runTest {
        withStore {
            val first = preview("old-token")
            val second = preview("current-token")
            val attempts = AtomicInteger()
            coEvery { manager.preview(any(), any(), any()) } coAnswers {
                PluginPreviewResult.Success(if (attempts.incrementAndGet() == 1) first else second)
            }
            ready()
            val item = viewModel.state.value.items.single()
            viewModel.download(item)
            viewModel.state.awaitValue { it.preview?.preview?.token == first.token && it.downloading == null }
            viewModel.dismissPreview()
            discarded.awaitValue { first.token in it }
            viewModel.download(item)
            val current = viewModel.state.awaitValue { it.preview?.preview?.token == second.token && it.downloading == null }
            viewModel.install(first.token, "test/plugin")
            assertEquals(current, viewModel.state.value)
            assertSame(second, viewModel.state.value.preview?.preview)
            assertNull(viewModel.state.value.installedId)
            coVerify(exactly = 0) { manager.install(any()) }
            coVerify(exactly = 1) { manager.discardPreview(first.token) }
            coVerify(exactly = 0) { manager.discardPreview(second.token) }
            coVerify(exactly = 0) { manager.enable(any(), any()) }
        }
    }

    @Test fun missingReleaseLogsItsResolutionExceptionWithoutStartingADownload(): Unit = runTest {
        withStore {
            val failure = NoMatchingReleaseException("matching HTTPS release asset not found")
            coEvery { client.resolveRelease(any()) } throws failure
            ready()
            val item = viewModel.state.value.items.single()

            viewModel.download(item)

            val failed = viewModel.state.awaitValue { it.downloading == null && item.key in it.itemProblems }
            assertEquals("RELEASE_NOT_FOUND", failed.itemProblems[item.key]?.code)
            assertEquals("", failed.itemProblems[item.key]?.detail)
            verify(exactly = 1) { FileLogger.w("PluginStore", match { it.contains(item.plugin.id) && it.contains("Release resolution") }, match { it === failure }) }
            coVerify(exactly = 0) { client.download(any(), any()) }
            coVerify(exactly = 0) { manager.preview(any(), any(), any()) }
        }
    }

    @Test fun networkDownloadFailureDoesNotLogPrivateExceptionTextOrThrowable(): Unit = runTest {
        withStore {
            val failure = IOException("https://synthetic:private-value@example.invalid/file?token=synthetic-token")
            val messages = mutableListOf<String>()
            every { FileLogger.w(any(), any(), any()) } answers { messages += secondArg<String>(); Unit }
            coEvery { client.resolveRelease(any()) } throws failure
            ready()
            val item = viewModel.state.value.items.single()

            viewModel.download(item)

            val failed = viewModel.state.awaitValue { it.downloading == null && item.key in it.itemProblems }
            assertEquals("DOWNLOAD_FAILED", failed.itemProblems[item.key]?.code)
            assertTrue(messages.any { it.contains(item.plugin.id) && it.contains("IOException") })
            assertFalse(messages.any { it.contains("private-value") || it.contains("synthetic-token") || it.contains("example.invalid/file") })
            verify(exactly = 0) { FileLogger.w(any(), any(), match { it === failure }) }
            coVerify(exactly = 0) { client.download(any(), any()) }
        }
    }

    private suspend fun withStore(block: suspend StoreFixture.() -> Unit) {
        val fixture = StoreFixture().also { fixtures += it }
        try { fixture.block() }
        finally { fixture.close() }
    }

    private inner class StoreFixture {
        val client = mockk<PluginIndexClient>()
        val sources = mockk<PluginIndexSourceRepository>()
        val settings = mockk<PluginStoreSettingsRepository>()
        val manager = mockk<PluginManager>()
        val sourceList = MutableStateFlow(listOf(SOURCE))
        val discarded = MutableStateFlow<Set<String>>(emptySet())
        private val releases = mutableListOf<CompletableDeferred<Unit>>()
        private val lateReplies = mutableListOf<LateReply<*>>()
        lateinit var viewModel: PluginStoreViewModel
            private set

        init {
            every { sources.sources } returns sourceList
            every { settings.downloadMirror } returns MutableStateFlow("")
            every { manager.plugins } returns MutableStateFlow<List<InstalledPlugin>>(emptyList())
            coEvery { manager.ensureLoaded() } returns Unit
            coEvery { client.readCachedIndex(any()) } returns null
            coEvery { client.fetchIndex(any(), any()) } coAnswers { snapshot() }
            every { client.isCompatible(any()) } returns true
            coEvery { sources.markFetched(any(), any()) } returns Unit
            coEvery { client.resolveRelease(any()) } returns ASSET
            coEvery { client.download(any(), any()) } coAnswers { downloadedPackage() }
            coEvery { manager.preview(any(), any(), any()) } returns PluginPreviewResult.Success(preview())
            coEvery { manager.discardPreview(any()) } coAnswers {
                val token = firstArg<String>()
                discarded.update { it + token }
            }
            coEvery { manager.install(any()) } returns PluginInstallResult.Success(installed())
        }

        fun start() {
            check(!::viewModel.isInitialized)
            viewModel = PluginStoreViewModel(client, sources, settings, manager)
        }

        suspend fun ready() {
            start()
            viewModel.state.awaitValue { !it.loading && it.items.isNotEmpty() }
        }

        fun gate() = CompletableDeferred<Unit>().also { releases += it }
        fun <T> lateReply(value: T) = LateReply(value).also { lateReplies += it }
        fun releaseAll() {
            releases.forEach { it.complete(Unit) }
            lateReplies.forEach { it.release() }
        }

        fun cancelScope() {
            if (::viewModel.isInitialized) viewModel.viewModelScope.cancel()
        }

        suspend fun close() {
            releaseAll()
            if (::viewModel.isInitialized) {
                try {
                    viewModel.state.value.preview?.preview?.token?.let { token ->
                        viewModel.dismissPreview()
                        discarded.awaitValue { token in it }
                    }
                } finally {
                    awaitIo { viewModel.viewModelScope.coroutineContext.job.cancelAndJoin() }
                }
            }
        }
    }

    private class LateReply<T>(private val value: T) {
        val entered = CompletableDeferred<Job>()
        private val lock = Any()
        private var waiting: Continuation<T>? = null
        private var released = false

        suspend fun await(): T = suspendCoroutine { continuation ->
            val resumeNow = synchronized(lock) {
                check(waiting == null)
                if (released) true else { waiting = continuation; false }
            }
            entered.complete(continuation.context.job)
            if (resumeNow) continuation.resume(value)
        }

        fun release() {
            val continuation = synchronized(lock) {
                released = true
                waiting.also { waiting = null }
            }
            continuation?.resume(value)
        }
    }

    private fun downloadedPackage() = DownloadedPluginPackage(
        temporary.newFile().apply { writeBytes(byteArrayOf(1, 2, 3)) }, ASSET, HASH, ASSET.url
    )
    private suspend fun <T> StateFlow<T>.awaitValue(predicate: (T) -> Boolean): T = awaitIo { first(predicate) }
    private suspend fun <T> awaitIo(block: suspend () -> T): T =
        withContext(Dispatchers.Default) { withTimeout(5_000) { block() } }

    companion object {
        private const val ID = "test.sample"
        private const val TOKEN = "preview-token"
        private val HASH = "a".repeat(64)
        private val SOURCE = PluginIndexSource("test-source", "Test source", "https://source.invalid/index.json", false)
        private val ASSET = PluginReleaseAsset("1.0.0", "${ID}_1.0.0.zip", "https://source.invalid/archive.zip", 3)
        private fun plugin(id: String = ID) = PluginIndexPlugin(
            id, LocalizedText.single(id), LocalizedText.single("Plugin description"), "Publisher",
            "https://github.com/test/plugin", version = "1.0.0"
        )
        private fun snapshot(plugin: PluginIndexPlugin = plugin(), stale: Boolean = false, fetchedAt: Long = System.currentTimeMillis()) =
            PluginIndexSnapshot(PluginIndexDocument(1, listOf(plugin)), stale, fetchedAt)
        private fun manifest() = PluginManifest(
            1, ID, LocalizedText.single("Sample plugin"), SemVer(1, 0, 0), "Publisher", "https://github.com/test/plugin",
            LocalizedText.single("Plugin description"), "MIT", "1.0.0"
        )
        private fun preview(token: String = TOKEN) = PluginPreview(
            token, manifest(), PluginContent(), null, HASH, HASH, HASH,
            PluginRiskSummary(false, false, false, false, false, false, false), Long.MAX_VALUE
        )
        private fun installed() = InstalledPlugin(
            PluginRecord(ID, "1.0.0", false, 1, archiveSha256 = HASH, manifestSha256 = HASH,
                installRevision = "revision-one", contentHash = HASH, fileHashes = emptyMap()),
            PluginStatus.DISABLED, manifest()
        )
    }
}
