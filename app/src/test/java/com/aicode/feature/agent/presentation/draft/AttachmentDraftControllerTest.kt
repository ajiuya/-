package com.aicode.feature.agent.presentation.draft

import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.agent.presentation.component.PendingUploadAttachment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlin.time.Duration.Companion.seconds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class AttachmentDraftControllerTest {
    @get:Rule val temporary = TemporaryFolder()

    private val key = AttachmentDraftKey("session-a", "/work", "source-a")
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        try {
            dispatcher.scheduler.runCurrent()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun initialReadMustFinishBeforeUploadingEditingOrSubmitting() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val read = CompletableDeferred<List<AttachmentDraftItem>>()
        coEvery { storage.store.read(key) } coAnswers { read.await() }
        val controller = controller(storage.store)
        controller.bind(key, source(key))
        runCurrent()

        assertTrue(controller.state.value.loading)
        assertFalse(controller.state.value.ready)
        assertNull(controller.captureUpload())
        assertNull(controller.beginSubmission(controller.state.value))
        controller.replace(listOf(pending("ignored.txt")))
        controller.remove(0)
        coVerify(exactly = 0) { storage.store.write(any(), any()) }

        val restored = pending("restored.txt")
        read.complete(listOf(stored(restored)))
        runCurrent()

        assertTrue(controller.state.value.ready)
        assertFalse(controller.state.value.loading)
        assertEquals(listOf(restored), controller.state.value.attachments)
        assertTrue(controller.captureUpload() != null)
    }

    @Test
    fun failedLoadCannotBeSentOrOverwrittenAndRetryRestoresTheOriginalDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val restored = pending("restored.txt")
        val storage = Storage(mapOf(key to listOf(stored(restored))))
        coEvery { storage.store.read(key) } throws IOException("fixture read failed")
        val controller = controller(storage.store)
        controller.bind(key, source(key))
        runCurrent()

        assertEquals(AttachmentDraftError.LOAD, controller.state.value.error)
        assertFalse(controller.state.value.ready)
        assertFalse(controller.state.value.loading)
        assertNull(controller.captureUpload())
        assertNull(controller.beginSubmission(controller.state.value))
        controller.clear()
        coVerify(exactly = 0) { storage.store.write(any(), any()) }

        coEvery { storage.store.read(key) } returns listOf(stored(restored))
        controller.retry()
        runCurrent()

        assertTrue(controller.state.value.ready)
        assertNull(controller.state.value.error)
        assertEquals(listOf(restored), controller.state.value.attachments)
        coVerify(exactly = 2) { storage.store.read(key) }
    }

    @Test
    fun attachmentsAndImagePayloadRestoreThroughNewControllersAndNewStoreInstances() = runTest(dispatcher, timeout = 15.seconds) {
        val directory = temporary.newFolder("drafts")
        val original = temporary.newFile("original.txt").apply { writeText("keep the original") }
        val ordinary = pending("original.txt").copy(localPath = original.absolutePath)
        val image = pendingImage()
        val firstStore = AttachmentDraftStore(directory)
        val first = controller(firstStore)
        first.bind(key, source(key))
        first.state.first { it.ready }
        first.replace(listOf(ordinary, image))
        val written = firstStore.read(key)
        assertStored(listOf(ordinary, image), written)
        first.close()

        val secondStore = AttachmentDraftStore(directory)
        val reopened = controller(secondStore)
        reopened.bind(key, source(key))
        val restored = reopened.state.first { it.ready }

        assertEquals(listOf(ordinary, image), restored.attachments)
        assertEquals(written, secondStore.read(key))
        assertEquals("AQID", restored.attachments[1].image!!.base64Data)
        assertEquals("keep the original", original.readText())
        val submission = requireNotNull(reopened.beginSubmission(restored))
        reopened.finishSubmission(submission, key.sessionId)
        reopened.state.first { !it.submitting }
        assertTrue(secondStore.read(key).isEmpty())
        assertEquals("keep the original", original.readText())
        reopened.removeSession(key.sessionId)
        assertTrue(secondStore.read(key).isEmpty())
        assertEquals("keep the original", original.readText())
        assertFalse(reopened.state.value.ready)
    }

    @Test
    fun sessionSourceAndWorkspaceEachHaveTheirOwnDraftAcrossGenerations() = runTest(dispatcher, timeout = 15.seconds) {
        val keys = listOf(
            key,
            key.copy(sessionId = "session-b"),
            key.copy(sourceIdentity = "source-b"),
            key.copy(workspacePath = "/other")
        )
        val storage = Storage()
        val controller = controller(storage.store)
        keys.forEachIndexed { index, selected ->
            controller.invalidate()
            controller.bind(selected, source(selected))
            runCurrent()
            assertTrue(controller.state.value.attachments.isEmpty())
            controller.replace(listOf(pending("draft-$index.txt")))
            runCurrent()
        }
        keys.reversed().forEach { selected ->
            controller.invalidate()
            controller.bind(selected, source(selected))
            runCurrent()
            assertEquals(selected, controller.state.value.key)
            val attachments = listOf(pending("draft-${keys.indexOf(selected)}.txt"))
            assertEquals(attachments, controller.state.value.attachments)
            val generation = controller.state.value.generation
            val oldUpload = requireNotNull(controller.captureUpload())
            controller.invalidate()
            controller.bind(selected, source(selected))
            runCurrent()

            assertTrue(controller.state.value.generation > generation)
            assertEquals(selected, controller.state.value.key)
            assertEquals(attachments, controller.state.value.attachments)
            assertThrows(CancellationException::class.java) { controller.add(oldUpload, pending("late.txt")) }
            assertStored(attachments, storage.records[selected])
        }
    }

    @Test
    fun uploadCapturedBeforeAnAToBToARoundTripIsRejected() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        val oldUpload = requireNotNull(controller.captureUpload())
        val other = key.copy(sessionId = "session-b")
        controller.invalidate()
        controller.bind(other, source(other))
        runCurrent()
        controller.invalidate()
        controller.bind(key, source(key))
        runCurrent()

        assertThrows(CancellationException::class.java) { controller.add(oldUpload, pending("late.txt")) }
        assertTrue(controller.state.value.attachments.isEmpty())
        val current = requireNotNull(controller.captureUpload())
        controller.verifyUpload(current)
        controller.add(current, pending("current.txt"))
        runCurrent()
        assertEquals(listOf(pending("current.txt")), controller.state.value.attachments)
    }

    @Test
    fun uploadVerificationChecksTheGenerationAgainAfterItsSourceCheckSuspends() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = controller(storage.store)
        var gate: Gate? = null
        controller.bind(key, AttachmentDraftSource(key.sourceIdentity) { gate?.awaitRelease() })
        runCurrent()
        val upload = requireNotNull(controller.captureUpload())
        val sourceGate = Gate().also { gate = it }
        val verification = async { runCatching { controller.verifyUpload(upload) }.exceptionOrNull() }
        sourceGate.entered.await()
        controller.invalidate()
        sourceGate.release.complete(Unit)

        assertTrue(verification.await() is CancellationException)
        assertFalse(controller.state.value.ready)
        coVerify(exactly = 0) { storage.store.write(any(), any()) }
    }

    @Test
    fun aChangedSourceRejectsUploadEvenWhileItsDraftKeyIsStillSelected() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = controller(storage.store)
        var current = true
        controller.bind(key, AttachmentDraftSource(key.sourceIdentity) {
            if (!current) throw CancellationException("fixture source changed")
        })
        runCurrent()
        val upload = requireNotNull(controller.captureUpload())
        current = false

        assertTrue(runCatching { controller.verifyUpload(upload) }.exceptionOrNull() is CancellationException)
        assertTrue(controller.state.value.attachments.isEmpty())
        coVerify(exactly = 0) { storage.store.write(any(), any()) }
    }

    @Test
    fun replacingOrClearingTheDraftInvalidatesUploadsThatStartedBeforeTheEdit() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        val beforeReplace = requireNotNull(controller.captureUpload())
        controller.replace(listOf(pending("replacement.txt")))
        assertThrows(CancellationException::class.java) { controller.add(beforeReplace, pending("late-one.txt")) }
        val beforeClear = requireNotNull(controller.captureUpload())
        controller.clear()
        assertThrows(CancellationException::class.java) { controller.add(beforeClear, pending("late-two.txt")) }
        runCurrent()

        assertTrue(controller.state.value.attachments.isEmpty())
        assertTrue(storage.records[key].orEmpty().isEmpty())
    }

    @Test
    fun beginningSubmissionRejectsRepeatedClicksAndUploadsFromBeforeTheSubmission() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        controller.replace(listOf(pending()))
        runCurrent()
        val expected = controller.state.value
        val oldUpload = requireNotNull(controller.captureUpload())
        val submission = requireNotNull(controller.beginSubmission(expected))

        assertTrue(controller.state.value.submitting)
        assertTrue(controller.isPending(submission))
        assertNull(controller.captureUpload())
        assertNull(controller.beginSubmission(expected))
        assertNull(controller.beginSubmission(controller.state.value))
        assertThrows(CancellationException::class.java) { controller.add(oldUpload, pending("late.txt")) }
        assertEquals(listOf(pending()), controller.state.value.attachments)

        controller.finishSubmission(submission, key.sessionId)
        runCurrent()
        assertFalse(controller.state.value.submitting)
        assertFalse(controller.isPending(submission))
        assertTrue(controller.state.value.attachments.isEmpty())
    }

    @Test
    fun aStaleExpectedRevisionCannotSubmitTheNewerDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        val stale = controller.state.value
        controller.replace(listOf(pending("newer.txt")))
        runCurrent()

        assertNull(controller.beginSubmission(stale))
        assertFalse(controller.state.value.submitting)
        assertEquals(listOf(pending("newer.txt")), controller.state.value.attachments)
    }

    @Test
    fun acceptedSnapshotClearsBothOriginalItemsWhenTheirValuesAreIdentical() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        val duplicate = pending()
        val upload = requireNotNull(controller.captureUpload())
        controller.add(upload, duplicate)
        controller.add(upload, duplicate)
        runCurrent()
        assertEquals(listOf(duplicate, duplicate), controller.state.value.attachments)
        val submission = requireNotNull(controller.beginSubmission(controller.state.value))
        controller.finishSubmission(submission, key.sessionId)
        runCurrent()

        assertTrue(controller.state.value.attachments.isEmpty())
        assertTrue(storage.records[key].orEmpty().isEmpty())
        assertFalse(controller.state.value.submitting)
        coVerify(exactly = 1) { storage.store.removeAccepted(key, submission.itemIds) }
    }

    @Test
    fun replacementDuringAcceptanceKeepsEveryReplacementEvenWhenItsValueMatchesTheSnapshot() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        controller.replace(listOf(pending()))
        runCurrent()
        val submission = requireNotNull(controller.beginSubmission(controller.state.value))
        val replacement = listOf(pending(), pending("later.txt"))
        controller.replace(replacement)
        runCurrent()
        controller.finishSubmission(submission, key.sessionId)
        runCurrent()

        assertEquals(replacement, controller.state.value.attachments)
        assertStored(replacement, storage.records[key])
        assertNull(controller.state.value.error)
    }

    @Test
    fun removingThenReaddingTheSameValueDuringAcceptancePreservesTheNewEntry() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        controller.replace(listOf(pending()))
        runCurrent()
        val submission = requireNotNull(controller.beginSubmission(controller.state.value))
        controller.remove(0)
        controller.replace(listOf(pending()))
        runCurrent()
        controller.finishSubmission(submission, key.sessionId)
        runCurrent()

        assertEquals(listOf(pending()), controller.state.value.attachments)
        assertStored(listOf(pending()), storage.records[key])
    }

    @Test
    fun aRejectedOrWrongSessionReceiptPreservesTheDraftAndAllowsRetry() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        controller.replace(listOf(pending(), pendingImage()))
        runCurrent()
        val before = controller.state.value.attachments
        for (receipt in listOf(null, "another-session")) {
            val submission = requireNotNull(controller.beginSubmission(controller.state.value))
            controller.finishSubmission(submission, receipt)
            assertEquals(before, controller.state.value.attachments)
            assertEquals(AttachmentDraftError.SUBMIT, controller.state.value.error)
            assertFalse(controller.state.value.submitting)
            assertTrue(controller.state.value.ready)
        }
        val retry = requireNotNull(controller.beginSubmission(controller.state.value))
        controller.finishSubmission(retry, key.sessionId)
        runCurrent()
        assertTrue(controller.state.value.attachments.isEmpty())
        assertNull(controller.state.value.error)
    }

    @Test
    fun aRepeatedAcceptanceCannotClearItemsAddedAfterTheFirstReceipt() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        controller.replace(listOf(pending()))
        runCurrent()
        val submission = requireNotNull(controller.beginSubmission(controller.state.value))
        controller.finishSubmission(submission, key.sessionId)
        runCurrent()
        controller.add(requireNotNull(controller.captureUpload()), pending("new.txt"))
        controller.finishSubmission(submission, key.sessionId)
        controller.finishSubmission(submission, null)
        runCurrent()

        assertEquals(listOf(pending("new.txt")), controller.state.value.attachments)
        assertNull(controller.state.value.error)
    }

    @Test
    fun acceptanceForAnInactiveSessionCannotClearTheVisibleSession() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        controller.replace(listOf(pending("session-a.txt")))
        runCurrent()
        val submission = requireNotNull(controller.beginSubmission(controller.state.value))
        val other = key.copy(sessionId = "session-b")
        controller.invalidate()
        controller.bind(other, source(other))
        runCurrent()
        controller.replace(listOf(pending("session-b.txt")))
        runCurrent()
        controller.finishSubmission(submission, key.sessionId)
        runCurrent()

        assertEquals(other, controller.state.value.key)
        assertEquals(listOf(pending("session-b.txt")), controller.state.value.attachments)
        assertTrue(storage.records[key].orEmpty().isEmpty())
        controller.invalidate()
        controller.bind(key, source(key))
        runCurrent()
        assertTrue(controller.state.value.attachments.isEmpty())
    }

    @Test
    fun failedSaveKeepsMemoryAndRetryPersistsTheExactDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        var fail = true
        coEvery { storage.store.write(key, any()) } coAnswers {
            if (fail) throw IOException("fixture disk full")
            storage.records[key] = secondArg<List<AttachmentDraftItem>>().toList()
        }
        val attachments = listOf(pending(), pendingImage())
        controller.replace(attachments)
        runCurrent()

        assertEquals(attachments, controller.state.value.attachments)
        assertEquals(AttachmentDraftError.SAVE, controller.state.value.error)
        assertTrue(controller.state.value.ready)
        assertTrue(storage.records[key].orEmpty().isEmpty())
        fail = false
        controller.retry()
        runCurrent()

        assertEquals(attachments, controller.state.value.attachments)
        assertNull(controller.state.value.error)
        assertStored(attachments, storage.records[key])
        coVerify(exactly = 2) { storage.store.write(key, any()) }
        coVerify(exactly = 1) { storage.store.read(key) }
    }

    @Test
    fun successfulInactiveWriteEvictsTheSavedEntryAndRebindingReadsStorageAgain() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        val write = Gate()
        coEvery { storage.store.write(key, any()) } coAnswers {
            val snapshot = secondArg<List<AttachmentDraftItem>>()
            write.awaitRelease()
            storage.records[key] = snapshot
        }
        try {
            controller.replace(listOf(pending("saved.txt")))
            write.entered.await()
            val other = key.copy(sessionId = "session-b")
            controller.invalidate()
            controller.bind(other, source(other))
            runCurrent()
            write.release.complete(Unit)
            runCurrent()
            storage.records[key] = listOf(stored(pending("updated-on-disk.txt")))
            controller.invalidate()
            controller.bind(key, source(key))
            runCurrent()

            assertEquals(listOf(pending("updated-on-disk.txt")), controller.state.value.attachments)
            coVerify(exactly = 2) { storage.store.read(key) }
        } finally {
            write.release.complete(Unit)
        }
    }

    @Test
    fun invalidatingAndRebindingTheSameKeyDuringWriteKeepsTheDirtyDraftWithoutARead() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        val write = Gate()
        coEvery { storage.store.write(key, any()) } coAnswers {
            val snapshot = secondArg<List<AttachmentDraftItem>>()
            write.awaitRelease()
            storage.records[key] = snapshot
        }
        try {
            controller.replace(listOf(pending("not-yet-saved.txt")))
            write.entered.await()
            val generation = controller.state.value.generation
            controller.invalidate()
            controller.bind(key, source(key))
            runCurrent()

            assertTrue(controller.state.value.ready)
            assertTrue(controller.state.value.generation > generation)
            assertEquals(listOf(pending("not-yet-saved.txt")), controller.state.value.attachments)
            coVerify(exactly = 1) { storage.store.read(key) }
            write.release.complete(Unit)
            runCurrent()
            assertStored(listOf(pending("not-yet-saved.txt")), storage.records[key])
            assertEquals(listOf(pending("not-yet-saved.txt")), controller.state.value.attachments)
        } finally {
            write.release.complete(Unit)
        }
    }

    @Test
    fun anOlderReadCannotReplaceLoadedItemIdsBeforeAnAcceptedSnapshotIsCleared() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val first = CompletableDeferred<List<AttachmentDraftItem>>()
        val second = CompletableDeferred<List<AttachmentDraftItem>>()
        var reads = 0
        coEvery { storage.store.read(key) } coAnswers { if (reads++ == 0) first.await() else second.await() }
        val controller = controller(storage.store)
        controller.bind(key, source(key))
        runCurrent()
        controller.bind(key, source(key))
        runCurrent()
        second.complete(listOf(stored(pending())))
        runCurrent()
        assertTrue(controller.state.value.ready)
        val submission = requireNotNull(controller.beginSubmission(controller.state.value))
        first.complete(listOf(stored(pending()).copy(id = "00000000-0000-0000-0000-000000000099")))
        runCurrent()
        controller.finishSubmission(submission, key.sessionId)
        runCurrent()

        assertTrue(controller.state.value.attachments.isEmpty())
        assertTrue(storage.records[key].orEmpty().isEmpty())
        assertFalse(controller.state.value.submitting)
        coVerify(exactly = 2) { storage.store.read(key) }
    }

    @Test
    fun lateRestoreAfterReplacementCannotOverwriteTheNewDraft() = runTest(dispatcher, timeout = 15.seconds) {
        assertLateRestoreCannotOverwrite { it.replace(listOf(pending("replacement.txt"))) }
    }

    @Test
    fun lateRestoreAfterClearCannotResurrectTheOldDraft() = runTest(dispatcher, timeout = 15.seconds) {
        assertLateRestoreCannotOverwrite { it.clear() }
    }

    @Test
    fun aLateReadFailureCannotTurnAnAlreadyLoadedDraftIntoALoadError() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val first = Gate()
        var reads = 0
        coEvery { storage.store.read(key) } coAnswers {
            if (reads++ == 0) {
                first.awaitRelease()
                throw IOException("late failed read")
            }
            listOf(stored(pending("current.txt")))
        }
        val controller = controller(storage.store)
        controller.bind(key, source(key))
        first.entered.await()
        controller.bind(key, source(key))
        runCurrent()
        first.release.complete(Unit)
        runCurrent()

        assertTrue(controller.state.value.ready)
        assertNull(controller.state.value.error)
        assertEquals(listOf(pending("current.txt")), controller.state.value.attachments)
        assertTrue(controller.beginSubmission(controller.state.value) != null)
    }

    @Test
    fun aReadFromAnInvalidatedGenerationCannotPublishIntoAReboundKey() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val oldRead = CompletableDeferred<List<AttachmentDraftItem>>()
        val newRead = CompletableDeferred<List<AttachmentDraftItem>>()
        var reads = 0
        coEvery { storage.store.read(key) } coAnswers { if (reads++ == 0) oldRead.await() else newRead.await() }
        val controller = controller(storage.store)
        controller.bind(key, source(key))
        runCurrent()
        controller.invalidate()
        controller.bind(key, source(key))
        runCurrent()
        oldRead.complete(listOf(stored(pending("stale.txt"))))
        runCurrent()

        assertFalse(controller.state.value.ready)
        assertTrue(controller.state.value.loading)
        assertTrue(controller.state.value.attachments.isEmpty())
        newRead.complete(listOf(stored(pending("fresh.txt"))))
        runCurrent()
        assertEquals(listOf(pending("fresh.txt")), controller.state.value.attachments)
    }

    @Test
    fun deletingASessionWhileItsReadIsPendingCannotRestoreOrRebindTheDeletedDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val other = key.copy(sessionId = "session-b")
        val storage = Storage(mapOf(other to listOf(stored(pending("other.txt")))))
        val read = CompletableDeferred<List<AttachmentDraftItem>>()
        coEvery { storage.store.read(key) } coAnswers { read.await() }
        val controller = controller(storage.store)
        controller.bind(key, source(key))
        runCurrent()
        controller.removeSession(key.sessionId)
        runCurrent()
        read.complete(listOf(stored(pending("deleted.txt"))))
        runCurrent()
        controller.bind(key, source(key))
        runCurrent()

        assertNull(controller.state.value.key)
        assertFalse(controller.state.value.ready)
        assertTrue(controller.state.value.attachments.isEmpty())
        coVerify(exactly = 1) { storage.store.read(key) }
        coVerify(exactly = 1) { storage.store.removeSession(key.sessionId) }
        controller.bind(other, source(other))
        runCurrent()
        assertEquals(listOf(pending("other.txt")), controller.state.value.attachments)
    }

    @Test
    fun deletingDuringASerializedWriteWaitsForItAndCannotRecreateTheSession() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        val other = key.copy(sessionId = "session-b")
        storage.records[other] = listOf(stored(pending("other.txt")))
        val mutex = Mutex()
        val write = Gate()
        val removed = CompletableDeferred<Unit>()
        val operations = mutableListOf<String>()
        coEvery { storage.store.write(key, any()) } coAnswers {
            val snapshot = secondArg<List<AttachmentDraftItem>>()
            mutex.withLock {
                write.awaitRelease()
                storage.records[key] = snapshot
                operations += "write"
            }
        }
        coEvery { storage.store.removeSession(key.sessionId) } coAnswers {
            mutex.withLock {
                storage.records.keys.removeAll { it.sessionId == key.sessionId }
                operations += "remove"
                removed.complete(Unit)
            }
        }
        try {
            controller.replace(listOf(pending("deleted.txt")))
            write.entered.await()
            val submission = requireNotNull(controller.beginSubmission(controller.state.value))
            controller.removeSession(key.sessionId)
            runCurrent()
            assertFalse(removed.isCompleted)
            assertFalse(controller.isPending(submission))
            assertFalse(controller.state.value.ready)
            write.release.complete(Unit)
            removed.await()
            controller.finishSubmission(submission, key.sessionId)
            runCurrent()

            assertEquals(listOf("write", "remove"), operations)
            assertFalse(key in storage.records)
            assertStored(listOf(pending("other.txt")), storage.records[other])
            assertTrue(controller.state.value.attachments.isEmpty())
        } finally {
            write.release.complete(Unit)
        }
    }

    @Test
    fun aQueuedWriteFinishesAfterTheOwnerIsCancelledWithoutPublishingIntoAClosedController() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val owner = Job()
        val controller = AttachmentDraftController(storage.store, CoroutineScope(owner + StandardTestDispatcher(testScheduler)))
        controller.bind(key, source(key))
        runCurrent()
        val write = Gate()
        coEvery { storage.store.write(key, any()) } coAnswers {
            val snapshot = secondArg<List<AttachmentDraftItem>>()
            write.awaitRelease()
            storage.records[key] = snapshot
        }
        try {
            controller.replace(listOf(pending("durable.txt")))
            write.entered.await()
            controller.close()
            val closedState = controller.state.value
            owner.cancel()
            runCurrent()
            assertFalse(owner.isCompleted)
            write.release.complete(Unit)
            owner.join()

            assertStored(listOf(pending("durable.txt")), storage.records[key])
            assertEquals(closedState, controller.state.value)
        } finally {
            write.release.complete(Unit)
            owner.cancelAndJoin()
        }
    }

    @Test
    fun closingTheControllerPreventsAPendingReadFromPublishingOrAcceptingUploads() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val read = CompletableDeferred<List<AttachmentDraftItem>>()
        coEvery { storage.store.read(key) } coAnswers { read.await() }
        val controller = controller(storage.store)
        controller.bind(key, source(key))
        runCurrent()
        controller.close()
        val closedState = controller.state.value
        read.complete(listOf(stored(pending("late.txt"))))
        runCurrent()
        controller.bind(key, source(key))

        assertEquals(closedState, controller.state.value)
        assertNull(controller.captureUpload())
        assertNull(controller.beginSubmission(closedState))
        coVerify(exactly = 0) { storage.store.write(any(), any()) }
    }

    @Test
    fun attachmentLimitRejectsANinthItemWithoutLosingTheEightExistingItems() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        val attachments = (1..8).map { pending("$it.txt") }
        controller.replace(attachments)
        runCurrent()
        val state = controller.state.value
        val upload = requireNotNull(controller.captureUpload())

        assertThrows(IllegalArgumentException::class.java) { controller.add(upload, pending("ninth.txt")) }
        assertThrows(IllegalArgumentException::class.java) { controller.replace(attachments + pending("ninth.txt")) }
        controller.remove(-1)
        controller.remove(8)
        assertEquals(state, controller.state.value)
        assertStored(attachments, storage.records[key])
    }

    @Test
    fun acceptanceAfterClosingAnOldControllerClearsOnlyItsIdsFromALiveControllersDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val store = AttachmentDraftStore(temporary.newFolder("late-acceptance"))
        val old = controller(store)
        old.bind(key, source(key))
        old.state.first { it.ready }
        val original = pending()
        old.replace(listOf(original))
        val originalItems = store.read(key)
        val submission = requireNotNull(old.beginSubmission(old.state.value))
        old.close()
        val closed = old.state.value
        val newItem = pending("new.txt")
        store.write(key, originalItems + stored(newItem))
        val current = controller(store)
        current.bind(key, source(key))
        current.state.first { it.ready }
        assertTrue(current.state.value.submitting)
        assertNull(current.captureUpload())
        assertNull(current.beginSubmission(current.state.value))
        val before = store.read(key)
        assertEquals(2, before.size)
        assertEquals(originalItems.single().id, before.first().id)
        assertNotEquals(before.first().id, before.last().id)
        old.finishSubmission(submission, key.sessionId)
        val accepted = current.state.first { it.ready && !it.submitting && it.attachments == listOf(newItem) }

        assertEquals(listOf(newItem), accepted.attachments)
        assertStored(listOf(newItem), store.read(key))
        assertEquals(before.last().id, store.read(key).single().id)
        assertEquals(closed, old.state.value)
        old.finishSubmission(submission, key.sessionId)
        runCurrent()
        assertEquals(listOf(newItem), current.state.value.attachments)
    }

    @Test
    fun anAcceptedEventBeforeALateReadFinishesPreventsTheAcceptedIdsFromReappearing() = runTest(dispatcher, timeout = 15.seconds) {
        val original = stored(pending())
        val later = stored(pending("new.txt"))
        val storage = Storage(mapOf(key to listOf(original, later)))
        val read = CompletableDeferred<List<AttachmentDraftItem>>()
        coEvery { storage.store.read(key) } coAnswers { read.await() }
        val controller = controller(storage.store)
        controller.bind(key, source(key))
        runCurrent()
        storage.store.removeAccepted(key, setOf(original.id))
        runCurrent()
        read.complete(listOf(original, later))
        runCurrent()

        assertTrue(controller.state.value.ready)
        assertEquals(listOf(pending("new.txt")), controller.state.value.attachments)
        assertStored(listOf(pending("new.txt")), storage.records[key])
    }

    @Test
    fun failedAcceptanceCleanupCanBeRetriedWithoutResendingTheAcceptedSnapshot() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        controller.replace(listOf(pending()))
        runCurrent()
        val submission = requireNotNull(controller.beginSubmission(controller.state.value))
        coEvery { storage.store.removeAccepted(key, any()) } throws IOException("fixture cleanup failed")
        controller.finishSubmission(submission, key.sessionId)
        runCurrent()

        assertEquals(AttachmentDraftError.SAVE, controller.state.value.error)
        assertTrue(controller.state.value.attachments.isEmpty())
        assertNull(controller.beginSubmission(controller.state.value))
        assertStored(listOf(pending()), storage.records[key])
        coEvery { storage.store.removeAccepted(key, any()) } coAnswers {
            storage.records[key] = emptyList()
            storage.accepted.emit(AttachmentDraftAcceptance(key, secondArg()))
            emptySet()
        }
        controller.retry()
        runCurrent()

        assertNull(controller.state.value.error)
        assertFalse(controller.state.value.submitting)
        assertTrue(storage.records[key].orEmpty().isEmpty())
        coVerify(exactly = 2) { storage.store.removeAccepted(key, submission.itemIds) }
    }

    @Test
    fun cleaningAnOlderAcceptanceCannotMarkAnUnsavedReplacementAsPersistedOrEvictIt() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val controller = readyController(storage.store)
        controller.replace(listOf(pending()))
        runCurrent()
        val submission = requireNotNull(controller.beginSubmission(controller.state.value))
        coEvery { storage.store.write(key, any()) } throws IOException("fixture replacement failed")
        val replacement = listOf(pending("unsaved-new.txt"))
        controller.replace(replacement)
        runCurrent()
        assertEquals(AttachmentDraftError.SAVE, controller.state.value.error)
        val other = key.copy(sessionId = "session-b")
        controller.invalidate()
        controller.bind(other, source(other))
        runCurrent()
        controller.finishSubmission(submission, key.sessionId)
        runCurrent()
        assertTrue(storage.records[key].orEmpty().isEmpty())
        controller.invalidate()
        controller.bind(key, source(key))
        runCurrent()

        assertEquals(replacement, controller.state.value.attachments)
        assertEquals(AttachmentDraftError.SAVE, controller.state.value.error)
        assertFalse(controller.state.value.submitting)
        coVerify(exactly = 1) { storage.store.read(key) }
        coEvery { storage.store.write(key, any()) } coAnswers {
            storage.records[key] = secondArg<List<AttachmentDraftItem>>().toList()
        }
        controller.retry()
        runCurrent()
        assertNull(controller.state.value.error)
        assertStored(replacement, storage.records[key])
    }

    @Test
    fun deletingAnotherSessionReportsADeletionErrorAndRetryTargetsThatSessionOnly() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage(mapOf(key to listOf(stored(pending("deleted.txt")))))
        val controller = readyController(storage.store)
        val deletion = Gate()
        var fail = true
        coEvery { storage.store.removeSession(key.sessionId) } coAnswers {
            if (fail) {
                deletion.awaitRelease()
                throw IOException("fixture deletion failed")
            }
            storage.records.keys.removeAll { it.sessionId == key.sessionId }
            Unit
        }
        try {
            controller.removeSession(key.sessionId)
            deletion.entered.await()
            val other = key.copy(sessionId = "session-b")
            controller.bind(other, source(other))
            runCurrent()
            controller.replace(listOf(pending("other.txt")))
            runCurrent()
            deletion.release.complete(Unit)
            runCurrent()

            assertEquals(AttachmentDraftError.DELETE, controller.state.value.error)
            assertEquals(other, controller.state.value.key)
            assertEquals(listOf(pending("other.txt")), controller.state.value.attachments)
            assertStored(listOf(pending("deleted.txt")), storage.records[key])
            fail = false
            controller.retry()
            runCurrent()

            assertNull(controller.state.value.error)
            assertEquals(other, controller.state.value.key)
            assertEquals(listOf(pending("other.txt")), controller.state.value.attachments)
            assertFalse(key in storage.records)
            assertStored(listOf(pending("other.txt")), storage.records[other])
            coVerify(exactly = 2) { storage.store.removeSession(key.sessionId) }
            coVerify(exactly = 0) { storage.store.removeSession(other.sessionId) }
        } finally {
            deletion.release.complete(Unit)
        }
    }

    @Test
    fun aSecondControllerSharingTheStoreCannotResubmitBeforeTheClosedOwnersReceiptArrives() = runTest(dispatcher, timeout = 15.seconds) {
        val storage = Storage()
        val old = readyController(storage.store)
        old.replace(listOf(pending()))
        runCurrent()
        val submission = requireNotNull(old.beginSubmission(old.state.value))
        old.close()
        val reopened = readyController(storage.store)

        assertEquals(listOf(pending()), reopened.state.value.attachments)
        assertTrue(reopened.state.value.submitting)
        assertNull(reopened.captureUpload())
        assertNull(reopened.beginSubmission(reopened.state.value))
        old.finishSubmission(submission, null)
        runCurrent()

        assertFalse(reopened.state.value.submitting)
        assertTrue(reopened.captureUpload() != null)
        val retry = requireNotNull(reopened.beginSubmission(reopened.state.value))
        reopened.finishSubmission(retry, key.sessionId)
        runCurrent()
        assertTrue(reopened.state.value.attachments.isEmpty())
        assertTrue(storage.records[key].orEmpty().isEmpty())
        assertNull(reopened.state.value.error)
    }

    private suspend fun TestScope.assertLateRestoreCannotOverwrite(edit: (AttachmentDraftController) -> Unit) {
        val storage = Storage()
        val first = CompletableDeferred<List<AttachmentDraftItem>>()
        var reads = 0
        coEvery { storage.store.read(key) } coAnswers {
            if (reads++ == 0) first.await() else listOf(stored(pending("loaded.txt")))
        }
        val controller = controller(storage.store)
        controller.bind(key, source(key))
        runCurrent()
        controller.bind(key, source(key))
        runCurrent()
        edit(controller)
        runCurrent()
        val edited = controller.state.value
        first.complete(listOf(stored(pending("stale.txt"))))
        runCurrent()

        assertEquals(edited, controller.state.value)
        assertNotEquals(listOf(pending("stale.txt")), controller.state.value.attachments)
        assertStored(edited.attachments, storage.records[key])
    }

    private fun TestScope.controller(store: AttachmentDraftStore) = AttachmentDraftController(store, backgroundScope)

    private fun TestScope.readyController(store: AttachmentDraftStore): AttachmentDraftController = controller(store).also {
        it.bind(key, source(key))
        runCurrent()
        assertTrue(it.state.value.ready)
    }

    private fun source(selected: AttachmentDraftKey) = AttachmentDraftSource(selected.sourceIdentity) {}

    private fun pending(name: String = "original.txt") = PendingUploadAttachment(
        name, "/work/.aicode/attachments/$name", "/fixture/$name", "text/plain", 7
    )

    private fun pendingImage() = PendingUploadAttachment(
        "image.png", "/work/.aicode/attachments/image.png", "/fixture/image.png", "image/png", 3,
        AgentImage("image/png", "AQID", "/work/.aicode/attachments/image.png")
    )

    private fun stored(value: PendingUploadAttachment) = AttachmentDraftItem(
        AgentAttachment(value.fileName, value.containerPath, value.localPath, value.mimeType, value.sizeBytes, value.image != null),
        value.image,
        UUID.nameUUIDFromBytes(value.fileName.toByteArray(Charsets.UTF_8)).toString()
    )

    private fun assertStored(expected: List<PendingUploadAttachment>, actual: List<AttachmentDraftItem>?) {
        val items = actual.orEmpty()
        assertEquals(expected.map { stored(it).attachment }, items.map { it.attachment })
        assertEquals(expected.map { it.image }, items.map { it.image })
        assertEquals(items.size, items.map { it.id }.distinct().size)
        items.forEach { assertEquals(it.id, UUID.fromString(it.id).toString()) }
    }

    private class Storage(initial: Map<AttachmentDraftKey, List<AttachmentDraftItem>> = emptyMap()) {
        val records = initial.toMutableMap()
        val store = mockk<AttachmentDraftStore>()
        val accepted = MutableSharedFlow<AttachmentDraftAcceptance>(extraBufferCapacity = 8)

        init {
            every { store.accepted } returns accepted
            coEvery { store.read(any()) } coAnswers { records[firstArg<AttachmentDraftKey>()].orEmpty().toList() }
            coEvery { store.write(any(), any()) } coAnswers {
                records[firstArg<AttachmentDraftKey>()] = secondArg<List<AttachmentDraftItem>>().toList()
            }
            coEvery { store.removeAccepted(any(), any()) } coAnswers {
                val key = firstArg<AttachmentDraftKey>()
                val ids = secondArg<Set<String>>()
                if (key in records) records[key] = records[key].orEmpty().filterNot { it.id in ids }
                accepted.emit(AttachmentDraftAcceptance(key, ids))
                records[key].orEmpty().mapTo(mutableSetOf()) { it.id }
            }
            coEvery { store.removeSession(any()) } coAnswers {
                val session = firstArg<String>()
                records.keys.removeAll { it.sessionId == session }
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
