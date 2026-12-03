package com.aicode.feature.settings.data.local

import android.app.Application
import android.content.ContextWrapper
import com.aicode.feature.settings.domain.model.ModelMetadata
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.*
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
class CustomModelMetadataStoreReplaceTest {
    @get:Rule val files = TemporaryFolder()
    private fun context(directory: () -> File) = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getCacheDir(): File = directory()
    }
    private fun store() = CustomModelMetadataStore(context { files.root })
    private fun meta(id: String, price: Double = 3.0) = ModelMetadata(id, contextTokens = 7000, inputCostUsdPerM = price)

    @Test
    fun renameAndSameNameReplaceKeepOtherModelsAndProviders() = runBlocking {
        val store = store()
        store.replace("a", null, "old", meta("old"))
        store.replace("a", null, "other", meta("other", 4.0))
        store.replace("b", null, "old", meta("old", 8.0))
        val saved = store.replace("a", "old", "new", meta("ignored", 5.0))
        assertEquals("new", saved.id)
        assertEquals(setOf("a:new", "a:other", "b:old"), store.all().keys)
        assertEquals(8.0, store.get("b", "old")!!.inputCostUsdPerM!!, 0.0)
        assertEquals(saved, store.getForEditing("a", "new"))
        val replaced = store.replace("a", "new", "new", saved.copy(inputCostUsdPerM = null))
        assertNull(replaced.inputCostUsdPerM)
        assertNull(store.get("a", "new")!!.inputCostUsdPerM)
    }

    @Test
    fun readerCannotObserveHalfARenameWhileProviderCommitIsPending() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        mockkStatic(Dispatchers::class)
        try {
            every { Dispatchers.IO } returns io
            assertSame(io, Dispatchers.IO)
            val store = store()
            store.replace("a", null, "old", meta("old"))
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val write = async {
                store.replace("a", "old", "new", meta("new")) {
                    entered.complete(Unit)
                    release.await()
                }
            }
            var pendingRead: Deferred<Map<String, ModelMetadata>>? = null
            try {
                entered.await()
                val readerEntered = CompletableDeferred<Unit>()
                val read = async {
                    readerEntered.complete(Unit)
                    store.all()
                }
                pendingRead = read
                runCurrent()
                assertTrue(readerEntered.isCompleted)
                assertFalse(read.isCompleted)
                release.complete(Unit)
                write.await()
                assertEquals(setOf("a:new"), read.await().keys)
            } finally {
                release.complete(Unit)
                withContext(NonCancellable) {
                    write.cancelAndJoin()
                    pendingRead?.cancelAndJoin()
                }
            }
        } finally {
            unmockkStatic(Dispatchers::class)
        }
    }

    @Test
    fun failedProviderCommitRestoresBothRenameKeysAndOtherProvider() = runBlocking {
        val store = store()
        store.replace("a", null, "old", meta("old"))
        store.replace("b", null, "same", meta("same", 9.0))
        val before = store.all()
        try {
            store.replace("a", "old", "new", meta("new")) { throw IOException("fixture commit failed") }
            fail("Provider commit failure must be returned")
        } catch (expected: IOException) {
            assertEquals("fixture commit failed", expected.message)
        }
        assertEquals(before, store.all())
    }

    @Test
    fun actualTemporaryFileWriteFailurePreservesOldJsonAndDoesNotInvokeCommit() = runBlocking {
        val original = store()
        original.replace("a", null, "old", meta("old"))
        val target = File(files.root, "custom-model-metadata.json")
        val before = target.readBytes()
        val blocked = files.newFile("not-a-cache-directory")
        var reads = 0
        val failing = CustomModelMetadataStore(context { if (++reads == 1) files.root else blocked })
        var committed = false
        try {
            failing.replace("a", "old", "new", meta("new")) { committed = true }
            fail("A real IO failure must escape replace")
        } catch (_: IOException) {
        }
        assertFalse(committed)
        assertArrayEquals(before, target.readBytes())
        assertEquals(setOf("a:old"), original.all().keys)
    }

    @Test
    fun corruptJsonIsNotOverwrittenAndEditingReadReportsFailure() = runBlocking {
        val target = File(files.root, "custom-model-metadata.json").apply { writeText("{broken-json") }
        val store = store()
        try {
            store.replace("a", "old", "new", meta("new"))
            fail("Invalid storage must not be treated as an empty map")
        } catch (_: kotlinx.serialization.SerializationException) {
        }
        try {
            store.getForEditing("a", "old")
            fail("Editing must not open an empty snapshot after read failure")
        } catch (_: kotlinx.serialization.SerializationException) {
        }
        assertEquals("{broken-json", target.readText())
    }
}
