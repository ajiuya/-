package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.dao.AgentRecoveryDao
import com.aicode.feature.agent.data.local.dao.RecoveryDaoFixture
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.RecoveryRequestEntity
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.workflow.AgentEvent
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.agent.presentation.component.PendingUploadAttachment
import com.aicode.feature.agent.presentation.component.RewindOption
import com.aicode.feature.agent.presentation.component.toAgentAttachments
import com.aicode.feature.agent.presentation.component.toAgentImages
import com.aicode.feature.agent.presentation.component.toPendingAttachment
import com.aicode.feature.agent.presentation.draft.AttachmentDraftError
import com.aicode.feature.agent.presentation.draft.AttachmentDraftItem
import com.aicode.feature.agent.presentation.draft.AttachmentDraftKey
import com.aicode.feature.agent.presentation.draft.AttachmentDraftSource
import com.aicode.feature.agent.presentation.draft.AttachmentDraftState
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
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
class AttachmentDraftViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var context: Context
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private lateinit var ledger: RecoveryDaoFixture
    private var beforeEnqueue: Gate? = null
    private var afterEnqueue: Gate? = null
    private var rejectEnqueue = false
    private var enqueueCalls = 0
    private val executions = mutableListOf<String>()
    private val vm get() = fixture.viewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("agent_input_drafts", Context.MODE_PRIVATE).edit().clear().commit()
        ledger = RecoveryDaoFixture()
        val gatedDao = object : AgentRecoveryDao by ledger.dao {
            override suspend fun enqueueRequest(request: RecoveryRequestEntity): RecoveryRequestEntity? {
                enqueueCalls++
                beforeEnqueue?.awaitRelease()
                val accepted = if (rejectEnqueue) null else ledger.dao.enqueueRequest(request)
                afterEnqueue?.awaitRelease()
                return accepted
            }

            override suspend fun invalidateRecoverySession(sessionId: String, reason: String, generationBump: Boolean, now: Long): Boolean {
                val invalidated = ledger.dao.invalidateRecoverySession(sessionId, reason, generationBump, now)
                val session = fixture.sessionRows[sessionId]
                val gate = ledger.sessions[sessionId]
                if (session != null && gate != null) {
                    fixture.sessionRows[sessionId] = session.copy(
                        executionGeneration = gate.executionGeneration,
                        autoDispatchBlockedReason = gate.autoDispatchBlockedReason
                    )
                }
                return invalidated
            }
        }
        val repository = RecoveryRepository(gatedDao)
        fixture = SubAgentViewModelQueueFixture(context, recovery = repository, configureBeforeStart = {
            sessionRows[OTHER] = sessionRows.getValue(PARENT).copy(id = OTHER, title = "Other")
            sessionRows.values.forEach(ledger::putSession)
            coEvery { sessions.initColdStartCleanup() } coAnswers { repository.initialize() }
            coEvery { sessions.getFirstSessionOfWorkspace(WORKSPACE) } coAnswers {
                sessionRows[PARENT] ?: sessionRows[OTHER]
            }
            coEvery { sessions.deleteSession(any()) } coAnswers {
                val id = firstArg<String>()
                repository.deleteSession(id)
                ledger.sessions.remove(id)
                sessionRows.remove(id)
                listOf(id)
            }
        })
        every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
            val request = firstArg<String>()
            flow {
                executions += request
                awaitCancellation()
            }
        }
        vm.setWorkspace(WORKSPACE)
        dispatcher.scheduler.runCurrent()
        vm.selectSession(PARENT)
        dispatcher.scheduler.runCurrent()
    }

    @After
    fun tearDown() {
        try {
            beforeEnqueue?.release?.complete(Unit)
            afterEnqueue?.release?.complete(Unit)
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun reopeningWithAFreshWorkspaceSelectionAndEmptySavedStateRestoresAttachmentsImagesAndRawText() = runTest(dispatcher, timeout = 15.seconds) {
        val firstSelection = WorkspaceRepository.Selection(null)
        val nextSelection = WorkspaceRepository.Selection(null)
        assertNotEquals(firstSelection.id, nextSelection.id)
        vm.setWorkspace(WORKSPACE, firstSelection.id)
        runCurrent()
        vm.selectSession(PARENT)
        awaitReady()
        val raw = " \nunfinished prompt\t "
        val attachments = listOf(pending(), pendingImage())
        val saved = saveDraft(raw, attachments)
        val persisted = fixture.attachmentDraftStore.read(requireNotNull(saved.key))
        val closedViewModel = vm
        val oldUpload = requireNotNull(closedViewModel.captureAttachmentUpload())
        val oldSelection = closedViewModel.captureAttachmentSelection()
        fixture.closeUi()
        runCurrent()
        val freshSavedState = SavedStateHandle()
        assertTrue(freshSavedState.keys().isEmpty())
        val reopened = fixture.reopenUi(freshSavedState)
        reopened.setWorkspace(WORKSPACE, nextSelection.id)
        runCurrent()
        reopened.selectSession(PARENT)
        val restored = awaitReady()

        assertEquals(saved.key, restored.key)
        assertEquals(attachments, restored.attachments)
        assertEquals(raw, reopened.inputDraft.first { it == raw })
        assertEquals("AQID", restored.attachments[1].image!!.base64Data)
        assertEquals(persisted, fixture.attachmentDraftStore.read(requireNotNull(restored.key)))
        assertStored(requireNotNull(restored.key), attachments)
        assertThrows(CancellationException::class.java) { oldSelection() }
        assertThrows(CancellationException::class.java) { closedViewModel.addAttachmentDraft(oldUpload, pending("late.txt")) }
        assertEquals(attachments, reopened.attachmentDraft.value.attachments)
        assertTrue(fixture.manager.queuedRequests.value[PARENT].orEmpty().isEmpty())
    }

    @Test
    fun switchingSessionsRestoresEachSessionsOwnAttachmentsAndRawText() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = listOf(pending("parent.txt"), pendingImage())
        val other = listOf(pending("other.txt"))
        val parentKey = requireNotNull(saveDraft(" parent raw ", parent).key)
        select(OTHER)
        assertTrue(vm.attachmentDraft.value.attachments.isEmpty())
        assertEquals("", vm.inputDraft.first { it.isEmpty() })
        val otherKey = requireNotNull(saveDraft(" other raw ", other).key)
        select(PARENT)

        assertEquals(parent, vm.attachmentDraft.value.attachments)
        assertEquals(" parent raw ", vm.inputDraft.first { it == " parent raw " })
        select(OTHER)
        assertEquals(other, vm.attachmentDraft.value.attachments)
        assertEquals(" other raw ", vm.inputDraft.first { it == " other raw " })
        assertStored(parentKey, parent)
        assertStored(otherKey, other)
        assertNotEquals(parentKey, otherKey)
    }

    @Test
    fun differentSourceIdentitiesAtTheSamePathAndModeCannotShareAttachments() = runTest(dispatcher, timeout = 15.seconds) {
        val mode = fixture.executionModeHolder.currentMode()
        val originalIdentity = fixture.attachmentDraftSourceIdentity
        val original = listOf(pending("source-a.txt"))
        val first = saveDraft("raw text", original)
        fixture.attachmentDraftSourceIdentity = "fixture-source-b"
        fixture.attachmentDraftSourceChanges.emit(Unit)
        val second = awaitReady()

        assertEquals(mode, fixture.executionModeHolder.currentMode())
        assertEquals(first.key!!.workspacePath, second.key!!.workspacePath)
        assertEquals(first.key!!.sessionId, second.key!!.sessionId)
        assertNotEquals(first.key!!.sourceIdentity, second.key!!.sourceIdentity)
        assertTrue(second.attachments.isEmpty())
        saveDraft("raw text", listOf(pending("source-b.txt")))
        fixture.attachmentDraftSourceIdentity = originalIdentity
        fixture.attachmentDraftSourceChanges.emit(Unit)
        assertEquals(original, awaitReady().attachments)
        fixture.attachmentDraftSourceIdentity = "fixture-source-b"
        fixture.attachmentDraftSourceChanges.emit(Unit)
        assertEquals(listOf(pending("source-b.txt")), awaitReady().attachments)
    }

    @Test
    fun aSessionRoundTripRejectsAnOldPickerSelectionAndItsLateUpload() = runTest(dispatcher, timeout = 15.seconds) {
        awaitReady()
        val upload = requireNotNull(vm.captureAttachmentUpload())
        val selection = vm.captureAttachmentSelection()
        select(OTHER)
        select(PARENT)

        assertThrows(CancellationException::class.java) { selection() }
        assertTrue(runCatching { vm.verifyAttachmentUpload(upload) }.exceptionOrNull() is CancellationException)
        assertThrows(CancellationException::class.java) { vm.addAttachmentDraft(upload, pending("late.txt")) }
        assertTrue(vm.attachmentDraft.value.attachments.isEmpty())
        assertStored(requireNotNull(vm.attachmentDraft.value.key), emptyList())
    }

    @Test
    fun aFreshWorkspaceSelectionRestoresTheSameDraftButRejectsTheOriginalUpload() = runTest(dispatcher, timeout = 15.seconds) {
        val firstSelection = WorkspaceRepository.Selection(null)
        val nextSelection = WorkspaceRepository.Selection(null)
        assertNotEquals(firstSelection.id, nextSelection.id)
        vm.setWorkspace(WORKSPACE, firstSelection.id)
        runCurrent()
        vm.selectSession(PARENT)
        runCurrent()
        awaitReady()
        val raw = " keep raw across workspace selections "
        val attachments = listOf(pending(), pendingImage())
        val saved = saveDraft(raw, attachments)
        val persisted = fixture.attachmentDraftStore.read(requireNotNull(saved.key))
        val upload = requireNotNull(vm.captureAttachmentUpload())
        val oldSelection = vm.captureAttachmentSelection()
        vm.setWorkspace(WORKSPACE, nextSelection.id)
        assertFalse(vm.attachmentDraft.value.ready)
        runCurrent()
        vm.selectSession(PARENT)
        runCurrent()
        val selected = awaitReady(afterGeneration = saved.generation)

        assertEquals(saved.key, selected.key)
        assertTrue(selected.generation > saved.generation)
        assertEquals(attachments, selected.attachments)
        assertEquals(raw, vm.inputDraft.first { it == raw })
        assertEquals(persisted, fixture.attachmentDraftStore.read(requireNotNull(selected.key)))
        assertThrows(CancellationException::class.java) { oldSelection() }
        assertTrue(runCatching { vm.verifyAttachmentUpload(upload) }.exceptionOrNull() is CancellationException)
        assertThrows(CancellationException::class.java) { vm.addAttachmentDraft(upload, pending("late.txt")) }
        assertEquals(attachments, vm.attachmentDraft.value.attachments)
        assertStored(requireNotNull(selected.key), attachments)
        assertEquals(0, enqueueCalls)
    }

    @Test
    fun uploadVerificationRejectsASourceChangeBeforeTheChangesFlowRebindsTheDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val state = awaitReady()
        val upload = requireNotNull(vm.captureAttachmentUpload())
        fixture.attachmentDraftSourceIdentity = "fixture-source-b"

        assertEquals(state.key, vm.attachmentDraft.value.key)
        assertTrue(runCatching { vm.verifyAttachmentUpload(upload) }.exceptionOrNull() is CancellationException)
        fixture.attachmentDraftSourceChanges.emit(Unit)
        assertTrue(awaitReady().attachments.isEmpty())
        assertEquals(0, enqueueCalls)
    }

    @Test
    fun selectingTheCurrentSessionRepeatedlyLeavesTheDraftReadyAndSendable() = runTest(dispatcher, timeout = 15.seconds) {
        val expected = saveDraft("send once", listOf(pending()))
        vm.selectSession(PARENT)
        vm.selectSession(PARENT)
        runCurrent()

        val ready = awaitReady()
        assertEquals(expected.key, ready.key)
        assertEquals(expected.attachments, ready.attachments)
        assertFalse(ready.submitting)
        markBusy()
        assertTrue(submit(vm.attachmentDraft.value, "send once"))
        awaitAcceptedDraft()
        assertEquals(listOf("send once"), queue().map { it.request })
        assertEquals(1, enqueueCalls)
    }

    @Test
    fun reusingTheCurrentEmptySessionLeavesItsDraftReadyAndSendable() = runTest(dispatcher, timeout = 15.seconds) {
        val expected = saveDraft("reuse empty session", listOf(pending()))
        val originalSessions = fixture.sessionRows.keys.toSet()
        vm.newSession().join()
        runCurrent()

        assertEquals(PARENT, vm.currentSessionId.value)
        val ready = awaitReady()
        assertEquals(expected.key, ready.key)
        assertEquals(expected.attachments, ready.attachments)
        assertFalse(ready.submitting)
        assertEquals(originalSessions, fixture.sessionRows.keys)
        markBusy()
        assertTrue(submit(vm.attachmentDraft.value, "reuse empty session"))
        awaitAcceptedDraft()
        assertEquals(listOf("reuse empty session"), queue().map { it.request })
    }

    @Test
    fun busyQueueClearsOnlyAfterDurableAcceptanceAndKeepsRawAndModelRequestsDistinct() = runTest(dispatcher, timeout = 15.seconds) {
        val raw = " \nqueued prompt\t "
        val model = "queued prompt\n\nAttachment manifest"
        val attachments = listOf(pending(), pendingImage())
        val expected = saveDraft(raw, attachments)
        markBusy()
        val uncommitted = Gate().also { beforeEnqueue = it }
        val committed = Gate().also { afterEnqueue = it }
        assertTrue(submit(expected, raw, model))
        uncommitted.entered.await()

        assertTrue(vm.attachmentDraft.value.submitting)
        assertEquals(attachments, vm.attachmentDraft.value.attachments)
        assertEquals(raw, vm.inputDraft.value)
        assertTrue(ledger.requests.isEmpty())
        assertTrue(queue().isEmpty())
        uncommitted.release.complete(Unit)
        committed.entered.await()
        assertEquals("queued prompt", payload(ledger.requests.values.single()).request)
        assertEquals(model, payload(ledger.requests.values.single()).modelRequest)
        assertEquals(attachments.toAgentAttachments(), payload(ledger.requests.values.single()).inputAttachments)
        assertTrue(vm.attachmentDraft.value.submitting)
        assertEquals(raw, vm.inputDraft.value)
        assertTrue(queue().isEmpty())
        committed.release.complete(Unit)
        val accepted = awaitAcceptedDraft()

        assertTrue(accepted.attachments.isEmpty())
        assertEquals("", vm.inputDraft.first { it.isEmpty() })
        assertNull(accepted.error)
        assertEquals(listOf("queued prompt"), queue().map { it.request })
        assertEquals(listOf(model), queue().map { it.modelRequest })
        assertEquals(attachments.toAgentImages(), queue().single().inputImages)
        assertEquals(attachments.toAgentAttachments(), queue().single().inputAttachments)
        assertStored(requireNotNull(expected.key), emptyList())
        assertTrue(executions.isEmpty())
        assertEquals(1, enqueueCalls)
    }

    @Test
    fun newerTextAndReplacementAttachmentsSurviveAnOlderSnapshotsAcceptance() = runTest(dispatcher, timeout = 15.seconds) {
        val original = listOf(pending(), pendingImage())
        val expected = saveDraft("original text", original)
        markBusy()
        val gate = Gate().also { afterEnqueue = it }
        assertTrue(submit(expected, "original text"))
        gate.entered.await()
        val replacements = original + pending("new.txt")
        saveDraft(" newer text ", replacements)
        gate.release.complete(Unit)
        val accepted = awaitAcceptedDraft()

        assertEquals(replacements, accepted.attachments)
        assertEquals(" newer text ", vm.inputDraft.first { it == " newer text " })
        assertEquals(original.toAgentAttachments(), queue().single().inputAttachments)
        assertEquals(original.toAgentImages(), queue().single().inputImages)
        assertEquals("original text", queue().single().request)
        assertStored(requireNotNull(expected.key), replacements)
        assertEquals(1, enqueueCalls)
    }

    @Test
    fun editingTextAwayAndBackDuringAcceptanceStillPreservesTheNewTextRevision() = runTest(dispatcher, timeout = 15.seconds) {
        val raw = " raw prompt "
        val expected = saveDraft(raw, listOf(pending()))
        markBusy()
        val gate = Gate().also { afterEnqueue = it }
        assertTrue(submit(expected, raw))
        gate.entered.await()
        vm.updateInputDraft("temporary edit")
        vm.updateInputDraft(raw)
        runCurrent()
        gate.release.complete(Unit)
        val accepted = awaitAcceptedDraft()

        assertTrue(accepted.attachments.isEmpty())
        assertEquals(raw, vm.inputDraft.first { it == raw })
        assertEquals(raw, preferences().getString(PARENT, null))
        assertEquals(listOf("raw prompt"), queue().map { it.request })
        assertStored(requireNotNull(expected.key), emptyList())
    }

    @Test
    fun rejectedEnqueuePreservesRawTextImagePayloadAndAllAttachments() = runTest(dispatcher, timeout = 15.seconds) {
        val raw = " rejected raw text "
        val attachments = listOf(pending(), pendingImage())
        val expected = saveDraft(raw, attachments)
        markBusy()
        rejectEnqueue = true
        assertTrue(submit(expected, raw))
        val failed = vm.attachmentDraft.first { !it.submitting && it.error == AttachmentDraftError.SUBMIT }

        assertEquals(attachments, failed.attachments)
        assertEquals("AQID", failed.attachments[1].image!!.base64Data)
        assertEquals(raw, vm.inputDraft.first { it == raw })
        assertEquals(raw, preferences().getString(PARENT, null))
        assertStored(requireNotNull(expected.key), attachments)
        assertTrue(ledger.requests.isEmpty())
        assertTrue(queue().isEmpty())
        assertEquals(1, enqueueCalls)
        assertTrue(executions.isEmpty())
    }

    @Test
    fun repeatedSubmitClicksWhileAcceptanceIsPendingEnqueueExactlyOnce() = runTest(dispatcher, timeout = 15.seconds) {
        val expected = saveDraft("only once", listOf(pendingImage()))
        markBusy()
        val gate = Gate().also { beforeEnqueue = it }
        assertTrue(submit(expected, "only once"))
        assertFalse(submit(expected, "only once"))
        assertFalse(submit(vm.attachmentDraft.value, "only once"))
        gate.entered.await()
        assertEquals(1, enqueueCalls)
        assertTrue(ledger.requests.isEmpty())
        gate.release.complete(Unit)
        awaitAcceptedDraft()

        assertEquals(1, enqueueCalls)
        assertEquals(1, ledger.requests.size)
        assertEquals(listOf("only once"), queue().map { it.request })
        assertTrue(vm.attachmentDraft.value.attachments.isEmpty())
        assertEquals("", vm.inputDraft.first { it.isEmpty() })
    }

    @Test
    fun staleRawTextOrAttachmentStateCannotSubmitANewerDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val expected = saveDraft("original", listOf(pending()))
        markBusy()
        vm.updateInputDraft("newer text")
        assertFalse(submit(expected, "original"))
        vm.replaceAttachmentDraft(listOf(pending("replacement.txt")))
        runCurrent()
        assertFalse(submit(expected, "newer text"))

        assertEquals("newer text", vm.inputDraft.first { it == "newer text" })
        assertEquals(listOf(pending("replacement.txt")), vm.attachmentDraft.value.attachments)
        assertFalse(vm.attachmentDraft.value.submitting)
        assertTrue(queue().isEmpty())
        assertTrue(ledger.requests.isEmpty())
        assertEquals(0, enqueueCalls)
        assertStored(requireNotNull(expected.key), listOf(pending("replacement.txt")))
    }

    @Test
    fun aSourceCheckFailureBeforeEnqueuePreservesTheOriginalDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val attachments = listOf(pendingImage())
        val expected = saveDraft("preserve this", attachments)
        markBusy()
        fixture.attachmentDraftSourceIdentity = "source-changed-before-flow"
        assertTrue(submit(expected, "preserve this"))
        val failed = vm.attachmentDraft.first { !it.submitting && it.error == AttachmentDraftError.SUBMIT }

        assertEquals(attachments, failed.attachments)
        assertEquals("preserve this", vm.inputDraft.first { it == "preserve this" })
        assertTrue(ledger.requests.isEmpty())
        assertEquals(0, enqueueCalls)
        assertStored(requireNotNull(expected.key), attachments)
    }

    @Test
    fun acceptanceAfterSwitchingSessionsClearsOnlyTheOriginalSessionsDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = saveDraft("parent send", listOf(pending("parent.txt")))
        markBusy()
        val gate = Gate().also { afterEnqueue = it }
        assertTrue(submit(parent, "parent send"))
        gate.entered.await()
        select(OTHER)
        val otherAttachments = listOf(pending("other.txt"), pendingImage())
        val other = saveDraft(" keep other ", otherAttachments)
        gate.release.complete(Unit)
        fixture.manager.queuedRequests.first { it[PARENT].orEmpty().size == 1 }
        runCurrent()

        assertEquals(OTHER, vm.currentSessionId.value)
        assertEquals(otherAttachments, vm.attachmentDraft.value.attachments)
        assertEquals(" keep other ", vm.inputDraft.first { it == " keep other " })
        assertStored(requireNotNull(parent.key), emptyList())
        assertStored(requireNotNull(other.key), otherAttachments)
        assertNull(preferences().getString(PARENT, null))
        select(PARENT)
        assertTrue(vm.attachmentDraft.value.attachments.isEmpty())
        assertEquals("", vm.inputDraft.first { it.isEmpty() })
        assertEquals(listOf("parent send"), queue().map { it.request })
    }

    @Test
    fun deletingASessionRemovesItsStoredDraftAndTextWhileKeepingOtherSessionsIntact() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = saveDraft("deleted raw", listOf(pending("deleted.txt"), pendingImage()))
        val oldUpload = requireNotNull(vm.captureAttachmentUpload())
        select(OTHER)
        val otherAttachments = listOf(pending("other.txt"))
        val other = saveDraft("other raw", otherAttachments)
        vm.deleteSession(PARENT).join()
        runCurrent()

        assertFalse(PARENT in fixture.sessionRows)
        assertEquals(OTHER, vm.currentSessionId.value)
        assertEquals(otherAttachments, vm.attachmentDraft.value.attachments)
        assertEquals("other raw", vm.inputDraft.first { it == "other raw" })
        assertNull(preferences().getString(PARENT, null))
        assertStored(requireNotNull(parent.key), emptyList())
        assertStored(requireNotNull(other.key), otherAttachments)
        assertThrows(CancellationException::class.java) { vm.addAttachmentDraft(oldUpload, pending("late.txt")) }
        assertTrue(ledger.requests.values.none { it.sessionId == PARENT })
    }

    @Test
    fun restoreInputDraftRestoresMetadataAndRawTextWithoutOpeningAnOrdinaryOriginalFile() = runTest(dispatcher, timeout = 15.seconds) {
        awaitReady()
        val metadata = listOf(pending("ordinary.txt").copy(localPath = "/never-open-this/ordinary.txt")).toAgentAttachments()
        vm.restoreInputDraft(" restored raw \n", metadata).join()
        runCurrent()
        val restored = vm.attachmentDraft.value

        assertEquals(" restored raw \n", vm.inputDraft.first { it == " restored raw \n" })
        assertEquals(metadata, restored.attachments.toAgentAttachments())
        assertTrue(restored.attachments.all { it.image == null })
        assertStored(requireNotNull(restored.key), restored.attachments)
        assertTrue(ledger.requests.isEmpty())
    }

    @Test
    fun aLateRestoreCannotOverwriteAReplacementMadeDuringConversion() = runTest(dispatcher, timeout = 15.seconds) {
        saveDraft("current", listOf(pending()))
        val replacement = listOf(pending("replacement.txt"))
        withGatedRestore { _, release ->
            saveDraft("newer raw", replacement)
            release()
        }

        assertEquals(replacement, vm.attachmentDraft.value.attachments)
        assertEquals("newer raw", vm.inputDraft.first { it == "newer raw" })
        assertStored(requireNotNull(vm.attachmentDraft.value.key), replacement)
    }

    @Test
    fun aLateRestoreFromAnEarlierWorkspaceSelectionCannotOverwriteTheRestoredStableDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val firstSelection = WorkspaceRepository.Selection(null)
        val nextSelection = WorkspaceRepository.Selection(null)
        assertNotEquals(firstSelection.id, nextSelection.id)
        vm.setWorkspace(WORKSPACE, firstSelection.id)
        runCurrent()
        vm.selectSession(PARENT)
        awaitReady()
        val raw = " stable draft before delayed restore "
        val attachments = listOf(pending(), pendingImage())
        val saved = saveDraft(raw, attachments)
        val persisted = fixture.attachmentDraftStore.read(requireNotNull(saved.key))
        var restoredGeneration = saved.generation
        withGatedRestore { _, release ->
            vm.setWorkspace(WORKSPACE, nextSelection.id)
            assertFalse(vm.attachmentDraft.value.ready)
            runCurrent()
            val generationBeforeSelection = vm.attachmentDraft.value.generation
            vm.selectSession(PARENT)
            runCurrent()
            val selected = awaitReady(afterGeneration = maxOf(saved.generation, generationBeforeSelection))
            restoredGeneration = selected.generation
            assertEquals(saved.key, selected.key)
            assertEquals(attachments, selected.attachments)
            assertEquals(raw, vm.inputDraft.first { it == raw })
            release()
        }

        assertTrue(restoredGeneration > saved.generation)
        assertEquals(saved.key, vm.attachmentDraft.value.key)
        assertEquals(restoredGeneration, vm.attachmentDraft.value.generation)
        assertEquals(attachments, vm.attachmentDraft.value.attachments)
        assertEquals(raw, vm.inputDraft.first { it == raw })
        assertEquals(persisted, fixture.attachmentDraftStore.read(requireNotNull(saved.key)))
        assertStored(requireNotNull(saved.key), attachments)
        assertEquals(0, enqueueCalls)
        assertTrue(ledger.requests.isEmpty())
    }

    @Test
    fun aLateRestoreCannotResurrectAClearedDraft() = runTest(dispatcher, timeout = 15.seconds) {
        saveDraft("current", listOf(pending()))
        withGatedRestore { _, release ->
            vm.clearInputDraft()
            runCurrent()
            release()
        }

        assertTrue(vm.attachmentDraft.value.attachments.isEmpty())
        assertEquals("", vm.inputDraft.first { it.isEmpty() })
        assertStored(requireNotNull(vm.attachmentDraft.value.key), emptyList())
        assertNull(preferences().getString(PARENT, null))
    }

    @Test
    fun aLateRestoreCannotRecreateADeletedSessionOrOverwriteAnotherSessionsDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = saveDraft("deleted", listOf(pending()))
        val otherAttachments = listOf(pending("other.txt"))
        withGatedRestore { _, release ->
            select(OTHER)
            saveDraft("other raw", otherAttachments)
            vm.deleteSession(PARENT).join()
            release()
        }

        assertEquals(OTHER, vm.currentSessionId.value)
        assertEquals(otherAttachments, vm.attachmentDraft.value.attachments)
        assertEquals("other raw", vm.inputDraft.first { it == "other raw" })
        assertStored(requireNotNull(parent.key), emptyList())
        assertStored(requireNotNull(vm.attachmentDraft.value.key), otherAttachments)
        assertNull(preferences().getString(PARENT, null))
    }

    @Test
    fun editingTextAwayAndBackDuringRestorePreventsTheOlderRestoreFromApplying() = runTest(dispatcher, timeout = 15.seconds) {
        val attachments = listOf(pending())
        saveDraft("current raw", attachments)
        withGatedRestore { _, release ->
            vm.updateInputDraft("temporary edit")
            vm.updateInputDraft("current raw")
            runCurrent()
            release()
        }

        assertEquals(attachments, vm.attachmentDraft.value.attachments)
        assertEquals("current raw", vm.inputDraft.first { it == "current raw" })
        assertStored(requireNotNull(vm.attachmentDraft.value.key), attachments)
    }

    @Test
    fun rewindPassesHistoricalMetadataThroughTheInputRestoreBoundary() = runTest(dispatcher, timeout = 15.seconds) {
        awaitReady()
        val metadata = listOf(pending("historical.txt")).toAgentAttachments()
        coEvery { fixture.messages.getMessageById("rewind-target") } returns AgentMessageEntity(
            "rewind-target", PARENT, MessageRole.USER.name, " historical prompt ", 1,
            attachmentsJson = Json.encodeToString(metadata)
        )
        var restore: Job? = null
        var callbacks = 0
        vm.executeRewindOption("rewind-target", RewindOption.RESTORE_CONVERSATION) { text, attachments ->
            callbacks++
            assertEquals(" historical prompt ", text)
            assertEquals(metadata, attachments)
            restore = vm.restoreInputDraft(text, attachments)
        }.join()
        requireNotNull(restore).join()
        runCurrent()

        assertEquals(1, callbacks)
        assertEquals(" historical prompt ", vm.inputDraft.first { it == " historical prompt " })
        assertEquals(metadata, vm.attachmentDraft.value.attachments.toAgentAttachments())
        assertStored(requireNotNull(vm.attachmentDraft.value.key), vm.attachmentDraft.value.attachments)
        coVerify(exactly = 1) { fixture.persistence.rewindConversation(PARENT, 1) }
        assertTrue(ledger.requests.isEmpty())
    }

    @Test
    fun aLateRewindResultCannotFillTheInputAfterTheUserEditsTheDraft() = runTest(dispatcher, timeout = 15.seconds) {
        saveDraft("current", listOf(pending()))
        val gate = Gate()
        coEvery { fixture.messages.getMessageById("rewind-target") } coAnswers {
            gate.awaitRelease()
            AgentMessageEntity("rewind-target", PARENT, MessageRole.USER.name, "old historical prompt", 1)
        }
        var callbacks = 0
        val rewind = vm.executeRewindOption("rewind-target", RewindOption.RESTORE_CONVERSATION) { _, _ -> callbacks++ }
        gate.entered.await()
        val replacement = listOf(pending("replacement.txt"))
        saveDraft("newer raw", replacement)
        gate.release.complete(Unit)
        rewind.join()
        runCurrent()

        assertEquals(0, callbacks)
        assertEquals("newer raw", vm.inputDraft.first { it == "newer raw" })
        assertEquals(replacement, vm.attachmentDraft.value.attachments)
        assertStored(requireNotNull(vm.attachmentDraft.value.key), replacement)
    }

    @Test
    fun sourceCaptureFailureBlocksSubmissionUntilAnExplicitRetrySucceeds() = runTest(dispatcher, timeout = 15.seconds) {
        val attachments = listOf(pending())
        saveDraft("preserved raw", attachments)
        coEvery { fixture.attachmentDraftSources.capture(any()) } throws IOException("fixture source unavailable")
        fixture.attachmentDraftSourceChanges.emit(Unit)
        val failed = vm.attachmentDraft.first { !it.loading && it.error == AttachmentDraftError.LOAD }

        assertFalse(failed.ready)
        assertNull(vm.captureAttachmentUpload())
        assertFalse(submit(failed, "preserved raw"))
        assertEquals("preserved raw", vm.inputDraft.first { it == "preserved raw" })
        coEvery { fixture.attachmentDraftSources.capture(any()) } returns
            AttachmentDraftSource(fixture.attachmentDraftSourceIdentity) {}
        vm.retryAttachmentDraft()
        val restored = awaitReady()

        assertEquals(attachments, restored.attachments)
        assertNull(restored.error)
        assertEquals("preserved raw", vm.inputDraft.value)
        assertEquals(0, enqueueCalls)
        assertStored(requireNotNull(restored.key), attachments)
    }

    @Test
    fun acceptanceAfterUiCloseClearsTheOriginalDraftInAnAlreadyReopenedUi() = runTest(dispatcher, timeout = 15.seconds) {
        val firstSelection = WorkspaceRepository.Selection(null)
        val nextSelection = WorkspaceRepository.Selection(null)
        assertNotEquals(firstSelection.id, nextSelection.id)
        vm.setWorkspace(WORKSPACE, firstSelection.id)
        runCurrent()
        vm.selectSession(PARENT)
        awaitReady()
        val expected = saveDraft(" close before acceptance ", listOf(pending(), pendingImage()))
        markBusy()
        val gate = Gate().also { afterEnqueue = it }
        assertTrue(submit(expected, " close before acceptance "))
        gate.entered.await()
        fixture.closeUi()
        runCurrent()
        val freshSavedState = SavedStateHandle()
        assertTrue(freshSavedState.keys().isEmpty())
        val reopened = fixture.reopenUi(freshSavedState)
        reopened.setWorkspace(WORKSPACE, nextSelection.id)
        runCurrent()
        reopened.selectSession(PARENT)
        val restored = awaitReady()
        assertEquals(expected.key, restored.key)
        assertEquals(expected.attachments, restored.attachments)
        assertTrue(restored.submitting)
        assertNull(reopened.captureAttachmentUpload())
        assertFalse(submit(restored, " close before acceptance "))
        assertEquals(" close before acceptance ", reopened.inputDraft.first { it == " close before acceptance " })
        gate.release.complete(Unit)
        val cleared = reopened.attachmentDraft.first { it.ready && !it.submitting && it.attachments.isEmpty() }

        assertEquals(PARENT, cleared.key!!.sessionId)
        assertEquals("", reopened.inputDraft.first { it.isEmpty() })
        assertNull(preferences().getString(PARENT, null))
        assertStored(requireNotNull(expected.key), emptyList())
        assertEquals(listOf("close before acceptance"), queue().map { it.request })
        assertEquals(1, enqueueCalls)
    }

    @Test
    fun acceptanceFromAClosedUiKeepsTheReopenedUisNewAttachmentAndTextRevision() = runTest(dispatcher, timeout = 15.seconds) {
        val raw = " same raw prompt "
        val original = listOf(pending(), pendingImage())
        val expected = saveDraft(raw, original)
        val before = fixture.attachmentDraftStore.read(requireNotNull(expected.key))
        markBusy()
        val gate = Gate().also { afterEnqueue = it }
        assertTrue(submit(expected, raw))
        gate.entered.await()
        fixture.closeUi()
        runCurrent()
        val reopened = fixture.reopenUi()
        reopened.setWorkspace(WORKSPACE)
        runCurrent()
        reopened.selectSession(PARENT)
        awaitReady()
        assertTrue(reopened.attachmentDraft.value.submitting)
        assertNull(reopened.captureAttachmentUpload())
        val added = pending("added-after-reopen.txt")
        val replacements = original + added
        reopened.replaceAttachmentDraft(replacements)
        reopened.updateInputDraft("temporary edit after reopen")
        reopened.updateInputDraft(raw)
        runCurrent()
        val edited = fixture.attachmentDraftStore.read(requireNotNull(expected.key))
        assertEquals(replacements.size, edited.size)
        assertTrue(edited.none { item -> before.any { it.id == item.id } })
        gate.release.complete(Unit)
        val accepted = reopened.attachmentDraft.first { it.ready && !it.submitting && it.attachments == replacements }

        assertEquals(replacements, accepted.attachments)
        assertEquals(raw, reopened.inputDraft.first { it == raw })
        assertEquals(raw, preferences().getString(PARENT, null))
        assertStored(requireNotNull(expected.key), replacements)
        assertEquals(edited.map { it.id }, fixture.attachmentDraftStore.read(requireNotNull(expected.key)).map { it.id })
        assertEquals(original.toAgentAttachments(), queue().single().inputAttachments)
        assertEquals(original.toAgentImages(), queue().single().inputImages)
        assertEquals(1, enqueueCalls)
    }

    @Test
    fun rejectionAfterUiCloseKeepsTheReopenedUisOriginalTextAndImageDraft() = runTest(dispatcher, timeout = 15.seconds) {
        val raw = " rejected after close "
        val original = listOf(pending(), pendingImage())
        val expected = saveDraft(raw, original)
        markBusy()
        rejectEnqueue = true
        val gate = Gate().also { beforeEnqueue = it }
        assertTrue(submit(expected, raw))
        gate.entered.await()
        fixture.closeUi()
        runCurrent()
        val reopened = fixture.reopenUi()
        reopened.setWorkspace(WORKSPACE)
        runCurrent()
        reopened.selectSession(PARENT)
        awaitReady()
        gate.release.complete(Unit)
        fixture.agentStates.first { it[PARENT] is AgentUIState.Error }
        runCurrent()

        assertEquals(original, reopened.attachmentDraft.value.attachments)
        assertEquals(raw, reopened.inputDraft.first { it == raw })
        assertEquals(raw, preferences().getString(PARENT, null))
        assertStored(requireNotNull(expected.key), original)
        assertTrue(queue().isEmpty())
        assertTrue(ledger.requests.isEmpty())
        assertEquals(1, enqueueCalls)
    }

    @Test
    fun selectingTheSameSessionRestartsAPendingSourceCaptureAndEventuallyAllowsSend() = runTest(dispatcher, timeout = 15.seconds) {
        saveDraft("pending source send", listOf(pending()))
        val gate = Gate()
        var captures = 0
        coEvery { fixture.attachmentDraftSources.capture(any()) } coAnswers {
            val current = captures++
            if (current == 0) gate.awaitRelease()
            AttachmentDraftSource(fixture.attachmentDraftSourceIdentity) {}
        }
        fixture.attachmentDraftSourceChanges.emit(Unit)
        gate.entered.await()
        assertFalse(vm.attachmentDraft.value.ready)
        vm.selectSession(PARENT)
        val ready = awaitReady()
        gate.release.complete(Unit)
        runCurrent()

        assertTrue(captures >= 2)
        assertEquals(listOf(pending()), ready.attachments)
        assertFalse(ready.loading)
        markBusy()
        assertTrue(submit(ready, "pending source send"))
        awaitAcceptedDraft()
        assertEquals(listOf("pending source send"), queue().map { it.request })
    }

    @Test
    fun synchronousSessionRoundTripReloadsTheCurrentDraftAndRejectsTheOldUpload() = runTest(dispatcher, timeout = 15.seconds) {
        val expected = saveDraft("parent draft", listOf(pending()))
        val upload = requireNotNull(vm.captureAttachmentUpload())
        vm.selectSession(OTHER)
        vm.selectSession(PARENT)
        val ready = awaitReady()

        assertEquals(expected.key, ready.key)
        assertEquals(expected.attachments, ready.attachments)
        assertThrows(CancellationException::class.java) { vm.addAttachmentDraft(upload, pending("late.txt")) }
        assertEquals("parent draft", vm.inputDraft.first { it == "parent draft" })
        markBusy()
        assertTrue(submit(ready, "parent draft"))
        awaitAcceptedDraft()
        assertEquals(listOf("parent draft"), queue().map { it.request })
        assertEquals(1, enqueueCalls)
    }

    @Test
    fun idleRunClearsTheDraftAfterDurableRequestAcceptance() = runTest(dispatcher, timeout = 15.seconds) {
        val raw = " idle prompt "
        val expected = saveDraft(raw, listOf(pending(), pendingImage()))
        val enqueue = Gate().also { beforeEnqueue = it }
        val persist = Gate()
        coEvery {
            fixture.persistence.persist(PARENT, MessageRole.USER, "idle prompt", id = any(),
                attachments = expected.attachments.toAgentAttachments(), recoveryRunId = any())
        } coAnswers {
            persist.awaitRelease()
        }
        val started = CompletableDeferred<Unit>()
        every { fixture.workflow.executeEvents(any(), any(), any()) } answers {
            val request = firstArg<String>()
            flow<AgentEvent> {
                executions += request
                started.complete(Unit)
                awaitCancellation()
            }
        }
        try {
            assertTrue(submit(expected, raw))
            enqueue.entered.await()

            assertTrue(vm.attachmentDraft.value.submitting)
            assertEquals(expected.attachments, vm.attachmentDraft.value.attachments)
            assertEquals(raw, vm.inputDraft.first { it == raw })
            assertEquals(raw, preferences().getString(PARENT, null))
            assertStored(requireNotNull(expected.key), expected.attachments)
            assertTrue(ledger.requests.isEmpty())
            assertTrue(ledger.runs.isEmpty())
            assertTrue(executions.isEmpty())
            assertFalse(started.isCompleted)
            assertEquals(1, enqueueCalls)

            enqueue.release.complete(Unit)
            persist.entered.await()
            val accepted = awaitAcceptedDraft()
            val request = ledger.requests.values.single()
            val persistedPayload = payload(request)
            val run = ledger.runs.values.single()
            assertEquals(PARENT, request.sessionId)
            assertEquals("RUNNING", request.status)
            assertEquals("idle prompt", persistedPayload.request)
            assertEquals("idle prompt", persistedPayload.modelRequest)
            assertEquals(WORKSPACE, persistedPayload.projectRoot)
            assertEquals(expected.attachments.toAgentAttachments(), persistedPayload.inputAttachments)
            assertEquals(request.id, run.requestId)
            assertEquals(PARENT, run.sessionId)
            assertEquals("RUNNING", run.status)
            assertEquals(run.id, request.activeRunId)
            assertEquals(request.generation, run.generation)
            assertEquals(request.id, fixture.recoveryRepository.request(request.id)?.id)
            assertEquals(persistedPayload, fixture.recoveryRepository.payload(request.id))
            assertEquals(run.id, fixture.recoveryRepository.runFor(request.id)?.id)
            assertTrue(fixture.recoveryRepository.isCurrent(run.id))
            assertTrue(accepted.attachments.isEmpty())
            assertEquals("", vm.inputDraft.first { it.isEmpty() })
            assertNull(preferences().getString(PARENT, null))
            assertStored(requireNotNull(expected.key), emptyList())
            assertTrue(executions.isEmpty())
            assertFalse(started.isCompleted)
            assertFalse(persist.release.isCompleted)
            assertEquals(1, enqueueCalls)
            assertTrue(queue().isEmpty())

            persist.release.complete(Unit)
            started.await()

            assertEquals(listOf("idle prompt"), executions)
            assertEquals(1, enqueueCalls)
            assertEquals(1, ledger.requests.size)
            assertEquals(1, ledger.runs.size)
            assertTrue(queue().isEmpty())
            assertTrue(vm.attachmentDraft.value.attachments.isEmpty())
        } finally {
            enqueue.release.complete(Unit)
            persist.release.complete(Unit)
        }
    }

    @Test
    fun anInitialSourceChangesFailureIsContainedAndRetryResubscribesToLiveChanges() = runTest(dispatcher, timeout = 15.seconds) {
        awaitReady()
        fixture.closeUi()
        runCurrent()
        var fail = true
        var subscriptions = 0
        every { fixture.attachmentDraftSources.changes } returns flow {
            subscriptions++
            if (fail) throw IOException("fixture initial source listener failed")
            emitAll(fixture.attachmentDraftSourceChanges)
        }
        val reopened = fixture.reopenUi()
        reopened.setWorkspace(WORKSPACE)
        runCurrent()
        reopened.selectSession(PARENT)
        runCurrent()
        val failed = reopened.attachmentDraft.first { !it.loading && it.error == AttachmentDraftError.LOAD }

        assertTrue(subscriptions > 0)
        assertFalse(failed.ready)
        assertNull(failed.key)
        assertNull(reopened.captureAttachmentUpload())
        assertFalse(submit(failed, ""))
        assertEquals(0, enqueueCalls)
        val failedSubscriptions = subscriptions
        fail = false
        reopened.retryAttachmentDraft()
        val recovered = awaitReady()
        assertTrue(subscriptions > failedSubscriptions)
        assertNull(recovered.error)
        assertTrue(recovered.attachments.isEmpty())
        val oldUpload = requireNotNull(reopened.captureAttachmentUpload())
        fixture.attachmentDraftSourceIdentity = "source-after-initial-listener-retry"
        fixture.attachmentDraftSourceChanges.emit(Unit)
        val changed = awaitReady()

        assertEquals(fixture.attachmentDraftSourceIdentity, changed.key!!.sourceIdentity)
        assertNotEquals(recovered.key, changed.key)
        assertNull(changed.error)
        assertTrue(changed.attachments.isEmpty())
        assertTrue(runCatching { reopened.verifyAttachmentUpload(oldUpload) }.exceptionOrNull() is CancellationException)
        assertTrue(ledger.requests.isEmpty())
    }

    @Test
    fun sourceChangesFailureAfterReadyPreservesTheDraftAndRetryRestoresLiveSourceObservation() = runTest(dispatcher, timeout = 15.seconds) {
        val raw = " preserved through listener failure "
        val attachments = listOf(pending(), pendingImage())
        val saved = saveDraft(raw, attachments)
        val originalIdentity = fixture.attachmentDraftSourceIdentity
        val failListener = CompletableDeferred<Unit>()
        var subscriptions = 0
        every { fixture.attachmentDraftSources.changes } returns flow {
            subscriptions++
            if (subscriptions == 1) {
                failListener.await()
                throw IOException("fixture source listener failed after ready")
            }
            emitAll(fixture.attachmentDraftSourceChanges)
        }
        vm.selectSession(PARENT)
        runCurrent()
        val ready = awaitReady()
        assertEquals(attachments, ready.attachments)
        assertEquals(1, subscriptions)
        failListener.complete(Unit)
        val failed = vm.attachmentDraft.first { !it.loading && it.error == AttachmentDraftError.LOAD }

        assertFalse(failed.ready)
        assertNull(failed.key)
        assertNull(vm.captureAttachmentUpload())
        assertFalse(submit(failed, raw))
        assertEquals(raw, vm.inputDraft.first { it == raw })
        assertEquals(raw, preferences().getString(PARENT, null))
        assertStored(requireNotNull(saved.key), attachments)
        vm.retryAttachmentDraft()
        val recovered = awaitReady()
        assertEquals(2, subscriptions)
        assertEquals(attachments, recovered.attachments)
        assertNull(recovered.error)
        fixture.attachmentDraftSourceIdentity = "source-after-ready-listener-retry"
        fixture.attachmentDraftSourceChanges.emit(Unit)
        assertTrue(awaitReady().attachments.isEmpty())
        fixture.attachmentDraftSourceIdentity = originalIdentity
        fixture.attachmentDraftSourceChanges.emit(Unit)
        val restored = awaitReady()

        assertEquals(attachments, restored.attachments)
        assertEquals(raw, vm.inputDraft.value)
        assertStored(requireNotNull(restored.key), attachments)
        assertEquals(0, enqueueCalls)
        assertTrue(ledger.requests.isEmpty())
    }

    @Test
    fun aDraftReadReturningAfterSourceObservationFailsCannotOverwriteTheLoadError() = runTest(dispatcher, timeout = 15.seconds) {
        val raw = " preserved during pending read "
        val attachments = listOf(pending(), pendingImage())
        val saved = saveDraft(raw, attachments)
        val key = requireNotNull(saved.key)
        val store = fixture.attachmentDraftStore
        val snapshot = store.read(key)
        val readEntered = CompletableDeferred<Unit>()
        val lateRead = CompletableDeferred<List<AttachmentDraftItem>>()
        val failListener = CompletableDeferred<Unit>()
        var subscriptions = 0
        every { fixture.attachmentDraftSources.changes } returns flow {
            subscriptions++
            if (subscriptions == 1) {
                failListener.await()
                throw IOException("fixture source listener failed during draft read")
            }
            emitAll(fixture.attachmentDraftSourceChanges)
        }
        mockkObject(store)
        try {
            coEvery { store.read(key) } coAnswers {
                readEntered.complete(Unit)
                lateRead.await()
            }
            vm.selectSession(PARENT)
            readEntered.await()
            assertTrue(vm.attachmentDraft.value.loading)
            assertFalse(vm.attachmentDraft.value.ready)
            failListener.complete(Unit)
            val failed = vm.attachmentDraft.first { !it.loading && it.error == AttachmentDraftError.LOAD }
            assertNull(failed.key)
            lateRead.complete(snapshot)
            runCurrent()

            assertEquals(failed, vm.attachmentDraft.value)
            assertFalse(vm.attachmentDraft.value.ready)
            assertNull(vm.captureAttachmentUpload())
            assertFalse(submit(failed, raw))
            assertEquals(raw, vm.inputDraft.first { it == raw })
            coVerify(exactly = 1) { store.read(key) }
            coEvery { store.read(key) } returns snapshot
            vm.retryAttachmentDraft()
            val recovered = awaitReady()

            assertEquals(attachments, recovered.attachments)
            assertEquals(2, subscriptions)
            assertNull(recovered.error)
            assertEquals(raw, vm.inputDraft.value)
            assertEquals(0, enqueueCalls)
            assertTrue(ledger.requests.isEmpty())
        } finally {
            failListener.complete(Unit)
            lateRead.complete(snapshot)
            runCurrent()
            unmockkObject(store)
        }
        assertStored(key, attachments)
    }

    private suspend fun TestScope.withGatedRestore(action: suspend TestScope.(Job, () -> Unit) -> Unit) {
        val metadata = pending("historical.txt").let {
            AgentAttachment(it.fileName, it.containerPath, it.localPath, it.mimeType, it.sizeBytes, false)
        }
        val converted = pending("historical.txt")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        mockkStatic(ATTACHMENT_UTILS)
        var restore: Job? = null
        try {
            every { metadata.toPendingAttachment() } answers {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "fixture conversion gate timed out" }
                converted
            }
            restore = vm.restoreInputDraft("late historical raw", listOf(metadata))
            assertTrue("restore conversion did not start", entered.await(5, TimeUnit.SECONDS))
            action(requireNotNull(restore)) { release.countDown() }
        } finally {
            release.countDown()
            restore?.join()
            unmockkStatic(ATTACHMENT_UTILS)
        }
        runCurrent()
    }

    private suspend fun awaitReady(sessionId: String = PARENT, afterGeneration: Long? = null): AttachmentDraftState =
        vm.attachmentDraft.first {
            it.ready && it.key?.sessionId == sessionId && it.key?.workspacePath == WORKSPACE &&
                it.key?.sourceIdentity == fixture.attachmentDraftSourceIdentity &&
                (afterGeneration == null || it.generation > afterGeneration)
        }

    private suspend fun TestScope.select(sessionId: String) {
        vm.selectSession(sessionId)
        awaitReady(sessionId)
        runCurrent()
    }

    private suspend fun TestScope.saveDraft(raw: String, attachments: List<PendingUploadAttachment>): AttachmentDraftState {
        val current = vm.currentSessionId.value ?: PARENT
        awaitReady(current)
        vm.updateInputDraft(raw)
        vm.replaceAttachmentDraft(attachments)
        runCurrent()
        val state = vm.attachmentDraft.value
        assertEquals(raw, vm.inputDraft.first { it == raw })
        assertEquals(attachments, state.attachments)
        assertStored(requireNotNull(state.key), attachments)
        return state
    }

    private fun markBusy(sessionId: String = PARENT) {
        fixture.jobs[sessionId] = Job()
    }

    private fun submit(expected: AttachmentDraftState, raw: String, modelRequest: String = raw.trim()): Boolean =
        vm.submitInputDraft(expected, raw, modelRequest, currentFile = null, selectedCode = null,
            inputImages = expected.attachments.toAgentImages(), inputAttachments = expected.attachments.toAgentAttachments())

    private suspend fun TestScope.awaitAcceptedDraft(): AttachmentDraftState {
        val state = vm.attachmentDraft.first { it.ready && !it.submitting }
        runCurrent()
        assertNull(state.error)
        return state
    }

    private suspend fun assertStored(key: AttachmentDraftKey, expected: List<PendingUploadAttachment>) {
        val stored = fixture.attachmentDraftStore.read(key)
        assertEquals(expected.toAgentAttachments(), stored.map { it.attachment })
        assertEquals(expected.map { it.image }, stored.map { it.image })
    }

    private fun queue() = fixture.manager.queuedRequests.value[PARENT].orEmpty()

    private fun payload(request: RecoveryRequestEntity) = Json.decodeFromString<RecoveryRequestPayload>(request.payloadJson)

    private fun preferences() = context.getSharedPreferences("agent_input_drafts", Context.MODE_PRIVATE)

    private fun pending(name: String = "original.txt") = PendingUploadAttachment(
        name, "/work/.aicode/attachments/$name", "/fixture/$name", "text/plain", 7
    )

    private fun pendingImage() = PendingUploadAttachment(
        "image.png", "/work/.aicode/attachments/image.png", "/fixture/image.png", "image/png", 3,
        AgentImage("image/png", "AQID", "/work/.aicode/attachments/image.png")
    )

    private class Gate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun awaitRelease() {
            entered.complete(Unit)
            release.await()
        }
    }

    companion object {
        private const val WORKSPACE = "/work"
        private const val OTHER = "other-root"
        private const val ATTACHMENT_UTILS = "com.aicode.feature.agent.presentation.component.ChatAttachmentUtilsKt"
    }
}
