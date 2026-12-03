package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.agent.presentation.component.PendingUploadAttachment
import com.aicode.feature.agent.presentation.draft.AttachmentDraftState
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
class ManagedSessionNavigationTest {
    private val dispatcher = StandardTestDispatcher()
    private val gates = mutableListOf<Gate>()
    private lateinit var context: Context
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private val vm get() = fixture.viewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("agent_input_drafts", Context.MODE_PRIVATE).edit().clear().commit()
        fixture = SubAgentViewModelQueueFixture(context, configureBeforeStart = {
            sessionRows[MANAGED] = row(MANAGED)
            sessionRows[OTHER] = row(OTHER)
            sessionRows[FOREIGN] = row(FOREIGN, OTHER_WORKSPACE)
            coEvery { sessions.getFirstSessionOfWorkspace(any<String>()) } coAnswers {
                val path = firstArg<String>()
                sessionRows.values.firstOrNull { it.workspacePath == path && it.parentId == null }
            }
            coEvery { sessions.getEmptySessionOfWorkspace(any<String>()) } returns null
            every { sessions.newSessionEntity(any<String>(), any(), any(), any()) } answers { row(CREATED, firstArg()) }
            coEvery { sessions.upsertSession(any()) } coAnswers {
                val session = firstArg<ChatSessionEntity>()
                sessionRows[session.id] = session
            }
        })
        vm.setWorkspace(WORKSPACE, SELECTION)
        dispatcher.scheduler.runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
    }

    @After
    fun tearDown() {
        try {
            gates.forEach { it.release.complete(Unit) }
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun successfulOpenSelectsAndPersistsWithoutCreatingOrExecutingARequest() = runTest(dispatcher, timeout = 15.seconds) {
        val expected = fixture.sessionRows.getValue(MANAGED)
        var checks = 0
        assertTrue(vm.openManagedSession(MANAGED, WORKSPACE, SELECTION) { checks++ })
        runCurrent()
        assertEquals(2, checks)
        assertEquals(MANAGED, vm.currentSessionId.value)
        assertEquals(MANAGED, fixture.savedSelections[WORKSPACE])
        assertEquals(SELECTION, vm.navigationScope.value?.selectionId)
        assertEquals(expected, fixture.sessionRows[MANAGED])
        assertTrue(fixture.jobs.isEmpty())
        assertTrue(fixture.manager.queuedRequests.value.values.all { it.isEmpty() })
        coVerify(exactly = 0) { fixture.sessions.upsertSession(any()) }
        coVerify(exactly = 0) { fixture.sessions.updateProviderModelWithDirectChildren(any(), any(), any()) }
        coVerify(exactly = 0) { fixture.recoveryRepository.claim(any(), any(), any()) }
        coVerify(exactly = 0) { fixture.recoveryRepository.clearExplicitHold(any()) }
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun missingChildAndOtherWorkspaceSessionsCannotReplaceTheCurrentSelection() = runTest(dispatcher, timeout = 15.seconds) {
        val scope = vm.navigationScope.value
        for (id in listOf("missing", CHILD, FOREIGN)) {
            assertFalse("Unexpected managed open for $id", vm.openManagedSession(id, WORKSPACE, SELECTION) {})
            assertEquals(PARENT, vm.currentSessionId.value)
            assertEquals(scope, vm.navigationScope.value)
        }
        runCurrent()
        assertEquals(PARENT, fixture.savedSelections[WORKSPACE])
        coVerify(exactly = 0) { fixture.selectionStore.save(CHILD, any()) }
        coVerify(exactly = 0) { fixture.selectionStore.save(FOREIGN, WORKSPACE) }
    }

    @Test
    fun samePathWithAnotherSelectionIdentityIsRejectedBeforeDatabaseLookup() = runTest(dispatcher, timeout = 15.seconds) {
        var checked = false
        assertFalse(vm.openManagedSession(MANAGED, WORKSPACE, "stale-selection") { checked = true })
        assertFalse(checked)
        assertEquals(PARENT, vm.currentSessionId.value)
        coVerify(exactly = 0) { fixture.sessions.getSessionById(MANAGED) }
    }

    @Test
    fun staleSourceIsRejectedBeforeDatabaseLookup() = runTest(dispatcher, timeout = 15.seconds) {
        val failure = runCatching {
            vm.openManagedSession(MANAGED, WORKSPACE, SELECTION) { throw CancellationException("source changed") }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(PARENT, vm.currentSessionId.value)
        coVerify(exactly = 0) { fixture.sessions.getSessionById(MANAGED) }
    }

    @Test
    fun sourceChangeWhileDatabaseIsLoadingIsCheckedAgainBeforeSelecting() = runTest(dispatcher, timeout = 15.seconds) {
        var current = true
        var checks = 0
        val pending = pendingOpen {
            checks++
            if (!current) throw CancellationException("source changed")
        }
        current = false
        pending.gate.release.complete(Unit)
        assertTrue(pending.result.await().exceptionOrNull() is CancellationException)
        assertEquals(2, checks)
        assertEquals(PARENT, vm.currentSessionId.value)
        assertEquals(PARENT, fixture.savedSelections[WORKSPACE])
    }

    @Test
    fun movedDatabaseRowCannotOpenInItsFormerWorkspace() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        fixture.sessionRows[MANAGED] = fixture.sessionRows.getValue(MANAGED).copy(workspacePath = OTHER_WORKSPACE)
        assertRejected(pending, PARENT)
    }

    @Test
    fun explicitSessionSelectionWinsOverAnOlderManagedDatabaseRead() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        vm.selectSession(OTHER)
        assertRejected(pending, OTHER)
        assertEquals(OTHER, fixture.savedSelections[WORKSPACE])
    }

    @Test
    fun directSessionSelectionWinsOverAnOlderManagedDatabaseRead() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        vm.setCurrentSessionId(OTHER)
        assertRejected(pending, OTHER)
    }

    @Test
    fun aSessionSelectionRoundTripDoesNotRestoreAnOlderManagedRequest() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        vm.selectSession(OTHER)
        vm.selectSession(PARENT)
        assertRejected(pending, PARENT)
    }

    @Test
    fun aNewSessionWinsOverAnOlderManagedDatabaseRead() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        coEvery { fixture.sessions.isSessionEmpty(PARENT) } returns false
        vm.newSession().join()
        assertEquals(CREATED, vm.currentSessionId.value)
        assertRejected(pending, CREATED)
        assertEquals(CREATED, fixture.savedSelections[WORKSPACE])
        coVerify(exactly = 1) { fixture.sessions.upsertSession(match { it.id == CREATED }) }
    }

    @Test
    fun changingWorkspaceWinsOverAnOlderManagedDatabaseRead() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        vm.setWorkspace(OTHER_WORKSPACE, "other-selection")
        runCurrent()
        assertEquals(FOREIGN, vm.currentSessionId.value)
        assertRejected(pending, FOREIGN)
        assertEquals(OTHER_WORKSPACE, vm.navigationScope.value?.workspace)
        assertEquals(FOREIGN, fixture.savedSelections[OTHER_WORKSPACE])
        coVerify(exactly = 0) { fixture.selectionStore.save(MANAGED, OTHER_WORKSPACE) }
    }

    @Test
    fun replacingWorkspaceAuthorityAtTheSamePathRejectsThePendingOpen() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        vm.setWorkspace(WORKSPACE, "new-source-same-path")
        runCurrent()
        assertRejected(pending, PARENT)
        assertEquals("new-source-same-path", vm.navigationScope.value?.selectionId)
    }

    @Test
    fun aSearchOpenAttemptInvalidatesAnOlderManagedReadBeforeItsOwnLookupFinishes() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        val search = gate()
        coEvery { fixture.chatSessions.getById(OTHER) } coAnswers {
            search.awaitRelease()
            fixture.sessionRows[OTHER]
        }
        vm.openChatSearchHit(ChatSearchHit(OTHER, "Other", "message", "hit", 1))
        search.entered.await()
        assertRejected(pending, PARENT)
        search.release.complete(Unit)
        assertEquals(OTHER, vm.currentSessionId.first { it == OTHER })
    }

    @Test
    fun aNewerManagedOpenWinsEvenWhenItTargetsTheSameSession() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        coEvery { fixture.sessions.getSessionById(MANAGED) } coAnswers { fixture.sessionRows[MANAGED] }
        assertTrue(vm.openManagedSession(MANAGED, WORKSPACE, SELECTION) {})
        val newerScope = vm.navigationScope.value
        pending.gate.release.complete(Unit)
        assertEquals(false, pending.result.await().getOrThrow())
        assertEquals(MANAGED, vm.currentSessionId.value)
        assertEquals(newerScope, vm.navigationScope.value)
    }

    @Test
    fun cancellingTheOpenWhileDatabaseIsLoadingDoesNotChangeSelection() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        pending.result.cancelAndJoin()
        pending.gate.release.complete(Unit)
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        assertEquals(PARENT, fixture.savedSelections[WORKSPACE])
        coVerify(exactly = 0) { fixture.selectionStore.save(MANAGED, any()) }
    }

    @Test
    fun automaticStartupSelectionDoesNotCancelAnExplicitManagedOpen() = runTest(dispatcher, timeout = 15.seconds) {
        fixture.closeUi()
        val startup = gate()
        coEvery { fixture.selectionStore.load(WORKSPACE) } coAnswers {
            startup.awaitRelease()
            PARENT
        }
        fixture.reopenUi().setWorkspace(WORKSPACE, SELECTION)
        val pending = pendingOpen()
        startup.entered.await()
        assertNull(vm.currentSessionId.value)
        startup.release.complete(Unit)
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        pending.gate.release.complete(Unit)
        assertTrue(pending.result.await().getOrThrow())
        runCurrent()
        assertEquals(MANAGED, vm.currentSessionId.value)
        assertEquals(MANAGED, fixture.savedSelections[WORKSPACE])
    }

    @Test
    fun successfulManagedOpenIsNotOverwrittenByALateStartupSelectionLoad() = runTest(dispatcher, timeout = 15.seconds) {
        fixture.closeUi()
        val startup = gate()
        coEvery { fixture.selectionStore.load(WORKSPACE) } coAnswers {
            startup.awaitRelease()
            PARENT
        }
        fixture.reopenUi().setWorkspace(WORKSPACE, SELECTION)
        startup.entered.await()
        assertTrue(vm.openManagedSession(MANAGED, WORKSPACE, SELECTION) {})
        startup.release.complete(Unit)
        runCurrent()
        assertEquals(MANAGED, vm.currentSessionId.value)
        assertEquals(MANAGED, fixture.savedSelections[WORKSPACE])
        assertFalse(vm.sessionsLoading.value)
        coVerify(exactly = 0) { fixture.sessions.upsertSession(any()) }
    }

    @Test
    fun managingThePendingTargetInvalidatesItsReadEvenWhenTheCurrentSessionIsUnaffected() = runTest(dispatcher, timeout = 15.seconds) {
        val pending = pendingOpen()
        vm.onManagedSessionsChanged(setOf(MANAGED))
        assertRejected(pending, PARENT)
    }

    @Test
    fun managedChangesClearSelectedDraftsAndReloadWithoutTouchingAnotherSessionsDrafts() = runTest(dispatcher, timeout = 15.seconds) {
        val parent = saveDraft(PARENT, "parent raw", "parent.txt")
        val other = saveDraft(OTHER, "other raw", "other.txt")
        vm.selectSession(PARENT)
        awaitDraft(PARENT)
        val oldUpload = requireNotNull(vm.captureAttachmentUpload())
        vm.updateChatSearchQuery("old search")
        fixture.sessionRows[PARENT] = fixture.sessionRows.getValue(PARENT).copy(workspacePath = OTHER_WORKSPACE)

        vm.onManagedSessionsChanged(setOf(PARENT, CHILD))
        assertNull(vm.currentSessionId.value)
        assertEquals("", vm.chatSearchQuery.value)
        assertTrue(runCatching { vm.addAttachmentDraft(oldUpload, pending("late.txt")) }.exceptionOrNull() is CancellationException)
        runCurrent()
        assertEquals(MANAGED, vm.currentSessionId.value)
        assertEquals(MANAGED, fixture.savedSelections[WORKSPACE])
        assertFalse(preferences().contains(PARENT))
        assertEquals("other raw", preferences().getString(OTHER, null))
        assertTrue(fixture.attachmentDraftStore.read(requireNotNull(parent.key)).isEmpty())
        assertEquals(listOf("other.txt"), fixture.attachmentDraftStore.read(requireNotNull(other.key)).map { it.attachment.fileName })
        vm.selectSession(OTHER)
        assertEquals(listOf(pending("other.txt")), awaitDraft(OTHER).attachments)
        assertEquals("other raw", vm.inputDraft.first { it == "other raw" })
        verify(exactly = 0) { fixture.workflow.executeEvents(any(), any(), any()) }
    }

    @Test
    fun managingAnUnselectedSessionKeepsTheCurrentSelectionDraftAndUploadValid() = runTest(dispatcher, timeout = 15.seconds) {
        val other = saveDraft(OTHER, "remove other", "other.txt")
        val parent = saveDraft(PARENT, "keep parent", "parent.txt")
        val scope = vm.navigationScope.value
        val upload = requireNotNull(vm.captureAttachmentUpload())

        vm.onManagedSessionsChanged(setOf(OTHER))
        runCurrent()
        assertEquals(PARENT, vm.currentSessionId.value)
        assertEquals(scope, vm.navigationScope.value)
        assertEquals("keep parent", vm.inputDraft.value)
        assertEquals(parent.attachments, vm.attachmentDraft.value.attachments)
        vm.verifyAttachmentUpload(upload)
        assertFalse(preferences().contains(OTHER))
        assertTrue(fixture.attachmentDraftStore.read(requireNotNull(other.key)).isEmpty())
        assertEquals(listOf("parent.txt"), fixture.attachmentDraftStore.read(requireNotNull(parent.key)).map { it.attachment.fileName })
        coVerify(exactly = 0) { fixture.sessions.upsertSession(any()) }
    }

    private suspend fun TestScope.pendingOpen(checkSelection: () -> Unit = {}): PendingOpen {
        val gate = gate()
        coEvery { fixture.sessions.getSessionById(MANAGED) } coAnswers {
            gate.awaitRelease()
            fixture.sessionRows[MANAGED]
        }
        val result = async { runCatching { vm.openManagedSession(MANAGED, WORKSPACE, SELECTION, checkSelection) } }
        gate.entered.await()
        return PendingOpen(gate, result)
    }

    private suspend fun TestScope.assertRejected(pending: PendingOpen, selected: String) {
        pending.gate.release.complete(Unit)
        assertEquals(false, pending.result.await().getOrThrow())
        runCurrent()
        assertEquals(selected, vm.currentSessionId.value)
        coVerify(exactly = 0) { fixture.selectionStore.save(MANAGED, any()) }
    }

    private suspend fun TestScope.saveDraft(sessionId: String, text: String, name: String): AttachmentDraftState {
        vm.selectSession(sessionId)
        awaitDraft(sessionId)
        vm.updateInputDraft(text)
        vm.replaceAttachmentDraft(listOf(pending(name)))
        runCurrent()
        val state = vm.attachmentDraft.value
        assertEquals(text, vm.inputDraft.first { it == text })
        assertEquals(listOf(name), fixture.attachmentDraftStore.read(requireNotNull(state.key)).map { it.attachment.fileName })
        return state
    }

    private suspend fun awaitDraft(sessionId: String): AttachmentDraftState = vm.attachmentDraft.first {
        it.ready && it.key?.sessionId == sessionId && it.key?.workspacePath == WORKSPACE &&
            it.key?.sourceIdentity == fixture.attachmentDraftSourceIdentity
    }

    private fun gate() = Gate().also(gates::add)

    private fun preferences() = context.getSharedPreferences("agent_input_drafts", Context.MODE_PRIVATE)

    private fun pending(name: String) = PendingUploadAttachment(
        name, "$WORKSPACE/.aicode/attachments/$name", "/fixture/$name", "text/plain", 7
    )

    private data class PendingOpen(val gate: Gate, val result: Deferred<Result<Boolean>>)

    private class Gate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun awaitRelease() {
            entered.complete(Unit)
            release.await()
        }
    }

    private companion object {
        const val WORKSPACE = "/work"
        const val OTHER_WORKSPACE = "/other"
        const val SELECTION = "managed-selection"
        const val MANAGED = "managed-root"
        const val OTHER = "another-root"
        const val FOREIGN = "foreign-root"
        const val CREATED = "created-root"

        fun row(id: String, path: String = WORKSPACE) = ChatSessionEntity(
            id, id, 1, 2, workspacePath = path, providerId = "provider", model = "model"
        )
    }
}
