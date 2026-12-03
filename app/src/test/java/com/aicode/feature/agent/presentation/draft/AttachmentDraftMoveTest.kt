package com.aicode.feature.agent.presentation.draft

import android.app.Application
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.agent.presentation.component.PendingUploadAttachment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.UUID
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class AttachmentDraftMoveTest {
    @get:Rule val temporary = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val controllers = mutableListOf<AttachmentDraftController>()
    private val gates = mutableListOf<Gate>()
    private val oldKey = AttachmentDraftKey("moved-session", "/work/old", "source-a")
    private val newKey = oldKey.copy(workspacePath = "/work/new", sourceIdentity = "source-b")

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        try {
            gates.forEach { it.release.complete(Unit) }
            controllers.forEach { it.close() }
            dispatcher.scheduler.runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun clearingMovedSessionRecordsAllowsTheSameIdToWriteInAnotherSourceAndMoveBack() = runTest(dispatcher, timeout = 15.seconds) {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val otherKey = oldKey.copy(sessionId = "unaffected-session")
        val old = listOf(stored("old.txt"))
        val other = listOf(stored("other.txt"))
        store.write(oldKey, old)
        store.write(otherKey, other)

        store.removeSession(oldKey.sessionId, permanently = false)
        assertTrue(store.read(oldKey).isEmpty())
        val moved = listOf(stored("new.txt"))
        store.write(newKey, moved)
        assertEquals(moved, store.read(newKey))
        assertEquals(other, store.read(otherKey))

        store.removeSession(oldKey.sessionId, permanently = false)
        assertTrue(store.read(newKey).isEmpty())
        assertTrue(store.read(oldKey).isEmpty())
        val returned = listOf(stored("returned.txt"))
        store.write(oldKey, returned)
        assertEquals(returned, AttachmentDraftStore(directory).read(oldKey))
        assertEquals(other, store.read(otherKey))
    }

    @Test
    fun controllerCanWriteAfterMovingToANewSourceAndDoesNotRestoreOldAttachmentsOnReturn() = runTest(dispatcher, timeout = 15.seconds) {
        val store = AttachmentDraftStore(temporary.newFolder("drafts"))
        val controller = controller(store)
        bindReady(controller, oldKey)
        controller.replace(listOf(pending("old.txt")))
        assertEquals(listOf("old.txt"), store.read(oldKey).map { it.attachment.fileName })
        val oldUpload = requireNotNull(controller.captureUpload())

        controller.clearSessionForMove(oldKey.sessionId)
        controller.bind(newKey, source(newKey))
        assertTrue(controller.state.first { it.ready && it.key == newKey }.attachments.isEmpty())
        assertThrows(CancellationException::class.java) { controller.add(oldUpload, pending("late.txt")) }
        controller.replace(listOf(pending("new.txt")))
        assertEquals(listOf("new.txt"), store.read(newKey).map { it.attachment.fileName })

        controller.clearSessionForMove(oldKey.sessionId)
        controller.bind(oldKey, source(oldKey))
        assertTrue(controller.state.first { it.ready && it.key == oldKey }.attachments.isEmpty())
        assertTrue(store.read(newKey).isEmpty())
        controller.replace(listOf(pending("returned.txt")))
        assertEquals(listOf("returned.txt"), store.read(oldKey).map { it.attachment.fileName })
        assertNull(controller.state.value.error)
    }

    @Test
    fun failedMoveCleanupRetriesWithoutPermanentlyDeletingTheSession() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage(mapOf(oldKey to listOf(stored("old.txt"))))
        var fail = true
        coEvery { storage.store.removeSession(oldKey.sessionId, false) } coAnswers {
            if (fail) throw IOException("fixture move cleanup failed")
            storage.records.keys.removeAll { it.sessionId == oldKey.sessionId }
            Unit
        }
        val controller = controller(storage.store)
        bindReady(controller, oldKey)
        controller.clearSessionForMove(oldKey.sessionId)
        controller.bind(newKey, source(newKey))
        runCurrent()
        assertEquals(AttachmentDraftError.DELETE, controller.state.value.error)
        assertFalse(controller.state.value.ready)
        assertNull(controller.captureUpload())
        coVerify(exactly = 0) { storage.store.read(newKey) }

        fail = false
        controller.retry()
        runCurrent()
        assertTrue(controller.state.value.ready)
        assertEquals(newKey, controller.state.value.key)
        assertNull(controller.state.value.error)
        assertTrue(controller.state.value.attachments.isEmpty())
        controller.replace(listOf(pending("retry.txt")))
        runCurrent()
        assertEquals(listOf("retry.txt"), storage.records[newKey].orEmpty().map { it.attachment.fileName })
        coVerify(exactly = 2) { storage.store.removeSession(oldKey.sessionId, false) }
        coVerify(exactly = 0) { storage.store.removeSession(oldKey.sessionId, true) }
    }

    @Test
    fun permanentStoreDeletionCannotBeUndoneByASubsequentMoveCleanup() = runTest(dispatcher, timeout = 15.seconds) {
        val store = AttachmentDraftStore(temporary.newFolder("drafts"))
        store.write(oldKey, listOf(stored("old.txt")))
        store.removeSession(oldKey.sessionId)
        store.removeSession(oldKey.sessionId, permanently = false)
        assertTrue(runCatching { store.write(newKey, listOf(stored("new.txt"))) }.exceptionOrNull() is CancellationException)
        assertTrue(runCatching { store.write(oldKey, listOf(stored("returned.txt"))) }.exceptionOrNull() is CancellationException)
        assertTrue(store.read(oldKey).isEmpty())
        assertTrue(store.read(newKey).isEmpty())
    }

    @Test
    fun permanentlyDeletedControllerCannotBeReboundOrRevivedByMoveCleanup() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = controller(storage.store)
        bindReady(controller, oldKey)
        val upload = requireNotNull(controller.captureUpload())
        controller.removeSession(oldKey.sessionId)
        runCurrent()
        controller.clearSessionForMove(oldKey.sessionId)
        controller.bind(newKey, source(newKey))
        runCurrent()
        controller.bind(oldKey, source(oldKey))
        runCurrent()
        assertFalse(controller.state.value.ready)
        assertNull(controller.captureUpload())
        assertThrows(CancellationException::class.java) { controller.add(upload, pending("late.txt")) }
        coVerify(exactly = 1) { storage.store.read(oldKey) }
        coVerify(exactly = 0) { storage.store.read(newKey) }
        coVerify(exactly = 1) { storage.store.removeSession(oldKey.sessionId, true) }
        coVerify(exactly = 1) { storage.store.removeSession(oldKey.sessionId, false) }
    }

    @Test
    fun bindingDuringMoveCleanupCannotReadStaleRecordsUploadOrSubmit() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage(mapOf(
            oldKey to listOf(stored("old.txt")),
            newKey to listOf(stored("older-visit.txt"))
        ))
        val cleanup = gate()
        coEvery { storage.store.removeSession(oldKey.sessionId, false) } coAnswers {
            cleanup.awaitRelease()
            storage.records.keys.removeAll { it.sessionId == oldKey.sessionId }
            Unit
        }
        val controller = controller(storage.store)
        bindReady(controller, oldKey)
        val upload = requireNotNull(controller.captureUpload())
        try {
            controller.clearSessionForMove(oldKey.sessionId)
            cleanup.entered.await()
            controller.bind(newKey, source(newKey))
            runCurrent()
            assertEquals(newKey, controller.state.value.key)
            assertTrue(controller.state.value.loading)
            assertFalse(controller.state.value.ready)
            assertNull(controller.captureUpload())
            assertNull(controller.beginSubmission(controller.state.value))
            controller.replace(listOf(pending("ignored.txt")))
            assertThrows(CancellationException::class.java) { controller.add(upload, pending("late.txt")) }
            coVerify(exactly = 0) { storage.store.read(newKey) }
            coVerify(exactly = 0) { storage.store.write(any(), any()) }

            cleanup.release.complete(Unit)
            runCurrent()
            assertTrue(controller.state.value.ready)
            assertTrue(controller.state.value.attachments.isEmpty())
            assertNull(controller.state.value.error)
            val fresh = requireNotNull(controller.captureUpload())
            controller.add(fresh, pending("fresh.txt"))
            runCurrent()
            assertEquals(listOf("fresh.txt"), storage.records[newKey].orEmpty().map { it.attachment.fileName })
            assertFalse(oldKey in storage.records)
        } finally {
            cleanup.release.complete(Unit)
        }
    }

    @Test
    fun anOldReadReturningAfterMoveCleanupCannotReplaceTheNewSourcesDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val oldItems = listOf(stored("old.txt"))
        val storage = Storage(mapOf(oldKey to oldItems))
        val oldRead = gate()
        var reads = 0
        coEvery { storage.store.read(oldKey) } coAnswers {
            if (reads++ == 0) {
                oldRead.awaitRelease()
                oldItems
            } else storage.records[oldKey].orEmpty()
        }
        val controller = controller(storage.store)
        controller.bind(oldKey, source(oldKey))
        oldRead.entered.await()
        controller.clearSessionForMove(oldKey.sessionId)
        controller.bind(newKey, source(newKey))
        runCurrent()
        assertTrue(controller.state.value.ready)
        controller.replace(listOf(pending("new.txt")))
        runCurrent()
        val current = controller.state.value
        oldRead.release.complete(Unit)
        runCurrent()
        assertEquals(current, controller.state.value)
        assertEquals(listOf("new.txt"), storage.records[newKey].orEmpty().map { it.attachment.fileName })
        controller.invalidate()
        bindReady(controller, oldKey)
        assertTrue(controller.state.value.attachments.isEmpty())
    }

    @Test
    fun moveCleanupWaitsForAnOldSerializedWriteBeforeAllowingANewDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val otherKey = oldKey.copy(sessionId = "unaffected-session")
        val otherItems = listOf(stored("other.txt"))
        storage.records[otherKey] = otherItems
        val controller = controller(storage.store)
        bindReady(controller, oldKey)
        val mutex = Mutex()
        val write = gate()
        val removed = CompletableDeferred<Unit>()
        val operations = mutableListOf<String>()
        coEvery { storage.store.write(oldKey, any()) } coAnswers {
            val snapshot = secondArg<List<AttachmentDraftItem>>()
            mutex.withLock {
                write.awaitRelease()
                storage.records[oldKey] = snapshot
                operations += "old-write"
            }
        }
        coEvery { storage.store.removeSession(oldKey.sessionId, false) } coAnswers {
            mutex.withLock {
                storage.records.keys.removeAll { it.sessionId == oldKey.sessionId }
                operations += "move-clear"
                removed.complete(Unit)
            }
        }
        try {
            controller.replace(listOf(pending("late-old.txt")))
            write.entered.await()
            val oldUpload = requireNotNull(controller.captureUpload())
            controller.clearSessionForMove(oldKey.sessionId)
            controller.bind(newKey, source(newKey))
            runCurrent()
            assertFalse(removed.isCompleted)
            assertFalse(controller.state.value.ready)
            assertThrows(CancellationException::class.java) { controller.add(oldUpload, pending("late-upload.txt")) }
            coVerify(exactly = 0) { storage.store.read(newKey) }

            write.release.complete(Unit)
            removed.await()
            runCurrent()
            assertEquals(listOf("old-write", "move-clear"), operations)
            assertFalse(oldKey in storage.records)
            assertEquals(otherItems, storage.records[otherKey])
            assertEquals(newKey, controller.state.value.key)
            assertTrue(controller.state.value.ready)
            assertTrue(controller.state.value.attachments.isEmpty())
            controller.replace(listOf(pending("new.txt")))
            runCurrent()
            assertEquals(listOf("new.txt"), storage.records[newKey].orEmpty().map { it.attachment.fileName })
            assertEquals(listOf(pending("new.txt")), controller.state.value.attachments)
            assertNull(controller.state.value.error)
        } finally {
            write.release.complete(Unit)
        }
    }

    private fun TestScope.controller(store: AttachmentDraftStore) = AttachmentDraftController(store, backgroundScope).also(controllers::add)

    private suspend fun TestScope.bindReady(controller: AttachmentDraftController, key: AttachmentDraftKey) {
        controller.bind(key, source(key))
        controller.state.first { it.ready && it.key == key }
        runCurrent()
    }

    private fun source(key: AttachmentDraftKey) = AttachmentDraftSource(key.sourceIdentity) {}

    private fun pending(name: String) = PendingUploadAttachment(
        name, "/work/.aicode/attachments/$name", "/fixture/$name", "text/plain", 7
    )

    private fun stored(name: String): AttachmentDraftItem {
        val value = pending(name)
        return AttachmentDraftItem(
            AgentAttachment(value.fileName, value.containerPath, value.localPath, value.mimeType, value.sizeBytes, false),
            null,
            UUID.nameUUIDFromBytes(name.toByteArray(Charsets.UTF_8)).toString()
        )
    }

    private fun gate() = Gate().also(gates::add)

    private class Storage(initial: Map<AttachmentDraftKey, List<AttachmentDraftItem>> = emptyMap()) {
        val records = initial.toMutableMap()
        val store = mockk<AttachmentDraftStore>()

        init {
            every { store.accepted } returns MutableSharedFlow<AttachmentDraftAcceptance>(extraBufferCapacity = 8)
            coEvery { store.read(any()) } coAnswers { records[firstArg<AttachmentDraftKey>()].orEmpty().toList() }
            coEvery { store.write(any(), any()) } coAnswers {
                records[firstArg<AttachmentDraftKey>()] = secondArg<List<AttachmentDraftItem>>().toList()
            }
            coEvery { store.removeSession(any(), any()) } coAnswers {
                val sessionId = firstArg<String>()
                records.keys.removeAll { it.sessionId == sessionId }
                Unit
            }
        }
    }

    private class Gate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun awaitRelease() {
            entered.complete(Unit)
            release.await()
        }
    }
}
