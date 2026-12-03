package com.aicode.feature.agent.presentation

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.aicode.feature.agent.data.local.dao.MessageLocation
import com.aicode.feature.agent.data.local.dao.UserMessageAnchor
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class ChatMessageNavigationViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private val vm get() = fixture.viewModel
    private val anchorRows = ConcurrentHashMap<String, MutableStateFlow<List<UserMessageAnchor>>>()
    private val pagedRows = ConcurrentHashMap<String, MutableStateFlow<List<AgentMessageEntity>>>()
    private val sessionStates = ConcurrentHashMap<String, MutableStateFlow<ChatSessionEntity?>>()
    private val locations = ConcurrentHashMap<Pair<String, String>, MessageLocation>()
    private val counts = ConcurrentHashMap<Pair<String, Long>, Int>()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        fixture = SubAgentViewModelQueueFixture(
            ApplicationProvider.getApplicationContext<Context>(),
            configureBeforeStart = {
                every { messages.getUserMessageAnchors(any(), any()) } answers {
                    anchors(firstArg())
                }
                every { messages.getMessagesBySessionPaged(any(), any()) } answers {
                    pagedRows.getOrPut(firstArg()) { MutableStateFlow(emptyList()) }
                }
                every { chatSessions.getByIdFlow(any()) } answers {
                    val id = firstArg<String>()
                    sessionStates.getOrPut(id) { MutableStateFlow(sessionRows[id]) }
                }
                coEvery { messages.getMessageLocation(any(), any()) } coAnswers {
                    locations[firstArg<String>() to secondArg<String>()]
                }
                coEvery { messages.countMessagesFromTimestamp(any(), any()) } coAnswers {
                    counts[firstArg<String>() to secondArg<Long>()] ?: 0
                }
                coEvery { sessions.getEmptySessionOfWorkspace(any<String>()) } returns null
                every { sessions.newSessionEntity(any<String>(), any(), any(), any()) } answers {
                    row(CREATED, firstArg())
                }
                coEvery { sessions.upsertSession(any()) } coAnswers {
                    val entity = firstArg<ChatSessionEntity>()
                    sessionRows[entity.id] = entity
                }
                coEvery { dependencies.defaultModelSettingsRepository.getDefaultProviderId() } returns "provider"
                coEvery { dependencies.defaultModelSettingsRepository.getDefaultModel() } returns "model"
            }
        )
        fixture.sessionRows[FOREIGN] = row(FOREIGN, OTHER_WORKSPACE)
    }

    @After
    fun tearDown() {
        try {
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun navigationIncludesTheWholeAnchorHistoryRatherThanOnlyTheLoadedPage() = runTest(dispatcher, timeout = 20.seconds) {
        val history = (1..60).map { anchor("user-$it", it.toLong(), "Question $it") }
        anchors().value = history
        pagedRows[PARENT] = MutableStateFlow(history.takeLast(2).map {
            AgentMessageEntity(it.id, PARENT, "USER", it.preview, it.timestamp)
        })
        val scope = startNavigation()
        val state = awaitNavigation(scope) { it.markers.size == 60 }
        val page = vm.messagesState.first { it.sessionId == PARENT && it.loaded }

        assertEquals(history.map { it.id }, state.markers.map { it.messageId })
        assertEquals(history.map { it.timestamp }, state.markers.map { it.timestamp })
        assertEquals(listOf("user-59", "user-60"), page.messages.map { it.id })
        assertEquals(30, page.limit)
        assertEquals(0L, state.generation)
        verify(exactly = 0) { fixture.messages.getMessagesBySession(any()) }
        coVerify(exactly = 0) { fixture.messages.getMessagesBySessionOnce(any()) }
    }

    @Test
    fun newSessionClearsTheOldDirectoryAndPendingLocation() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("old"))
        target("old", count = 45)
        val oldScope = startNavigation()
        vm.openNavigationAnchor(oldScope, "old")
        val oldRequest = awaitPrepared("old")
        coEvery { fixture.sessions.isSessionEmpty(PARENT) } returns false

        vm.newSession().join()
        runCurrent()
        val newScope = requireNotNull(vm.navigationScope.value)
        val state = awaitNavigation(newScope)

        assertEquals(CREATED, newScope.sessionId)
        assertNotEquals(oldScope, newScope)
        assertTrue(state.markers.isEmpty())
        assertFalse(state.failed)
        assertNull(vm.pendingScrollMessage.value)
        assertNull(vm.messageLocationFailure.value)
        assertFalse(vm.isNavigationScopeCurrent(oldScope))
        assertFalse(vm.confirmMessageLocation(oldRequest))
    }

    @Test
    fun knownSystemNotificationSourcesAreFilteredWithoutDependingOnTheirTextPrefix() = runTest(dispatcher, timeout = 20.seconds) {
        val kinds = listOf(AgentNotificationKind.BACKGROUND_TASK, AgentNotificationKind.SUBAGENT, AgentNotificationKind.AGENT_MESSAGE)
        val inputIds = kinds.mapIndexed { index, kind ->
            val seq = fixture.notifications.enqueue(PARENT, notification(kind, "system-$index"))
            seq to "system-$index"
        }.toMap()
        every { fixture.recoveryRepository.observeNotificationInputMessageIds(PARENT) } returns MutableStateFlow(inputIds)
        anchors().value = listOf(anchor("user")) + inputIds.values.map { anchor(it, preview = "No notification prefix") }
        val scope = startNavigation()
        vm.chatNotificationTimeline.first { it.first == PARENT && it.second.size == 3 }
        val state = awaitNavigation(scope) { it.markers.map { marker -> marker.messageId } == listOf("user") }

        assertEquals(listOf(ChatNavigationMarker("user", 10, "Question")), state.markers)
        assertFalse(state.failed)
    }

    @Test
    fun userMetadataPreservesAUserWhoLiterallyTypedTheNotificationPrefix() = runTest(dispatcher, timeout = 20.seconds) {
        val text = "$BACKGROUND_NOTIFICATION_PREFIX literal user input"
        val seq = fixture.notifications.enqueue(PARENT, notification(AgentNotificationKind.USER_MESSAGE, "literal", text))
        every { fixture.recoveryRepository.observeNotificationInputMessageIds(PARENT) } returns
            MutableStateFlow(mapOf(seq to "literal"))
        anchors().value = listOf(anchor("literal", preview = text, background = true))
        val scope = startNavigation()
        val state = awaitNavigation(scope) { it.markers.size == 1 }

        assertEquals("literal", state.markers.single().messageId)
        assertEquals("[系统通知 - 非用户输入] lit…", state.markers.single().preview)
    }

    @Test
    fun mixedNotificationSourcesCreateOneMarkerUsingOnlyTheUserMessagePreview() = runTest(dispatcher, timeout = 20.seconds) {
        val systemSeq = fixture.notifications.enqueue(PARENT, notification(AgentNotificationKind.BACKGROUND_TASK, "background", "private tool result"))
        val userSeq = fixture.notifications.enqueue(PARENT, notification(AgentNotificationKind.USER_MESSAGE, "user", "  Keep\nthis request  "))
        every { fixture.recoveryRepository.observeNotificationInputMessageIds(PARENT) } returns
            MutableStateFlow(mapOf(systemSeq to "mixed", userSeq to "mixed"))
        anchors().value = listOf(
            anchor("mixed", preview = "$BACKGROUND_NOTIFICATION_PREFIX private tool result", background = true)
                .copy(hasMorePreview = true)
        )
        val scope = startNavigation()
        val state = awaitNavigation(scope) { it.markers.size == 1 }

        assertEquals(listOf(ChatNavigationMarker("mixed", 10, "Keep this request")), state.markers)
        assertFalse(state.markers.single().preview.contains("private"))
    }

    @Test
    fun legacyRowsWithoutSourceMetadataOnlyUseTheRecognizablePrefixFallback() {
        val rows = listOf(
            anchor("legacy-notification", background = true),
            anchor("unknown-unprefixed", 11, "Unclassified old row"),
            anchor("ordinary-user", 12, "Question")
        )

        val markers = chatNavigationMarkers(rows, emptyList())

        assertEquals(listOf("unknown-unprefixed", "ordinary-user"), markers.map { it.messageId })
        assertEquals(listOf(11L, 12L), markers.map { it.timestamp })
    }

    @Test
    fun navigationPreviewTruncatesAtEighteenUnicodeCodePointsWithoutSplittingEmoji() {
        val exact = "a".repeat(17) + "😀"
        val shortened = chatNavigationPreview(exact + "Z")

        assertEquals(exact, chatNavigationPreview(exact))
        assertEquals(exact + "…", shortened)
        assertEquals(19, shortened.codePointCount(0, shortened.length))
        assertEquals("😀".repeat(18) + "…", chatNavigationPreview("😀".repeat(19)))
    }

    @Test
    fun navigationPreviewFlattensUnicodeWhitespaceAndRespectsTheBoundedDaoPreviewFlag() {
        assertEquals("Alpha Beta Gamma", chatNavigationPreview(" \tAlpha\n\rBeta\u00a0\u2003Gamma  "))
        assertEquals("short…", chatNavigationPreview("short", truncated = true))
        assertEquals("", chatNavigationPreview("\n\t\u00a0\u2003 ", truncated = true))
        assertEquals("x".repeat(18) + "…", chatNavigationPreview("x".repeat(128), truncated = true))
    }

    @Test
    fun retryNavigationRestartsAnAnchorFlowAfterItReportsFailure() = runTest(dispatcher, timeout = 20.seconds) {
        val subscriptions = AtomicInteger()
        every { fixture.messages.getUserMessageAnchors(PARENT, any()) } answers {
            flow {
                if (subscriptions.incrementAndGet() == 1) throw IOException("anchor query failed")
                emit(listOf(anchor("recovered")))
            }
        }
        val scope = startNavigation()
        val failed = awaitNavigation(scope) { it.failed }
        assertTrue(failed.markers.isEmpty())

        vm.retryNavigation()
        val recovered = awaitNavigation(scope) { it.markers.singleOrNull()?.messageId == "recovered" }

        assertFalse(recovered.failed)
        assertEquals(2, subscriptions.get())
        assertEquals(scope, recovered.scope)
    }

    @Test
    fun missingDirectoryEntriesAndForeignOrStaleScopesNeverStartLocationLookup() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("known"))
        val scope = startNavigation()
        val invalidScopes = listOf(
            scope.copy(workspace = OTHER_WORKSPACE),
            scope.copy(selectionId = "other-selection"),
            scope.copy(sessionId = CHILD),
            scope.copy(revision = scope.revision - 1)
        )

        vm.openNavigationAnchor(scope, "missing")
        invalidScopes.forEach {
            assertFalse(vm.isNavigationScopeCurrent(it))
            vm.openNavigationAnchor(it, "known")
        }
        runCurrent()

        assertTrue(vm.isNavigationScopeCurrent(scope))
        assertNull(vm.pendingScrollMessage.value)
        assertNull(vm.messageLocationFailure.value)
        coVerify(exactly = 0) { fixture.messages.getMessageLocation(any(), any()) }
        coVerify(exactly = 0) { fixture.messages.countMessagesFromTimestamp(any(), any()) }
    }

    @Test
    fun locatingAnUnloadedTargetUsesTheLightweightTimestampCountAndFiveRowMargin() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("old", 100))
        target("old", timestamp = 100, count = 82)
        val scope = startNavigation()
        assertFalse(vm.messagesState.first { it.sessionId == PARENT && it.loaded }.messages.any { it.id == "old" })

        vm.openNavigationAnchor(scope, "old")
        val request = awaitPrepared("old")

        assertEquals(scope, request.scope)
        assertEquals(0L, request.generation)
        assertEquals(87, request.messageLimit)
        assertTrue(vm.isMessageLocationCurrent(request))
        val page = vm.messagesState.first { it.sessionId == PARENT && it.loaded && it.limit >= request.messageLimit }
        assertEquals(87, page.limit)
        coVerify(exactly = 1) { fixture.messages.getMessageLocation(PARENT, "old") }
        coVerify(exactly = 1) { fixture.messages.countMessagesFromTimestamp(PARENT, 100) }
        coVerify(exactly = 0) { fixture.messages.getMessageById(any()) }
        coVerify(exactly = 0) { fixture.messages.getMessagesBySessionOnce(any()) }
        coVerify(exactly = 0) { fixture.messages.insert(any()) }
        coVerify(exactly = 0) { fixture.messages.updateMessageContent(any(), any()) }
    }

    @Test
    fun zeroCountKeepsTheDefaultThirtyRowsAndNeverShrinksAnExpandedWindow() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("near", 200), anchor("far", 100))
        target("near", timestamp = 200, count = 0)
        target("far", timestamp = 100, count = 70)
        val scope = startNavigation()

        vm.openNavigationAnchor(scope, "near")
        val first = awaitPrepared("near")
        assertEquals(30, first.messageLimit)
        vm.consumePendingScroll(first)
        vm.openNavigationAnchor(scope, "far")
        val expanded = awaitPrepared("far")
        assertEquals(75, expanded.messageLimit)
        vm.consumePendingScroll(expanded)
        vm.openNavigationAnchor(scope, "near")
        val last = awaitPrepared("near")

        assertEquals(75, last.messageLimit)
        assertNotEquals(first.requestId, last.requestId)
        assertEquals(75, vm.messagesState.first { it.sessionId == PARENT && it.limit == 75 }.limit)
    }

    @Test
    fun aTargetDeletedAfterDirectoryLoadClearsPendingAndReportsTheMatchingFailure() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("deleted"))
        val scope = startNavigation()

        vm.openNavigationAnchor(scope, "deleted")
        val request = requireNotNull(vm.pendingScrollMessage.value)
        val failure = vm.messageLocationFailure.first { it != null }

        assertEquals(request, failure)
        assertNull(vm.pendingScrollMessage.value)
        assertFalse(vm.isMessageLocationCurrent(request))
        coVerify(exactly = 0) { fixture.messages.countMessagesFromTimestamp(any(), any()) }
        vm.consumeMessageLocationFailure(request)
        assertNull(vm.messageLocationFailure.value)
    }

    @Test
    fun aLocationCountReadFailureClearsPendingWithoutPublishingAPreparedRequest() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("broken"))
        target("broken")
        coEvery { fixture.messages.countMessagesFromTimestamp(PARENT, 10) } throws IOException("count failed")
        val scope = startNavigation()

        vm.openNavigationAnchor(scope, "broken")
        val request = requireNotNull(vm.pendingScrollMessage.value)
        val failure = requireNotNull(vm.messageLocationFailure.first { it != null })

        assertEquals(request, failure)
        assertFalse(failure.prepared)
        assertNull(vm.pendingScrollMessage.value)
        assertEquals(30, vm.messagesState.first { it.sessionId == PARENT && it.loaded }.limit)
    }

    @Test
    fun confirmRereadsTheTargetAndMatchingConsumptionOnlyClearsThatPreparedRequest() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("target"))
        target("target", count = 50)
        val scope = startNavigation()
        vm.openNavigationAnchor(scope, "target")
        val request = awaitPrepared("target")
        vm.messagesState.first { it.sessionId == PARENT && it.loaded && it.limit >= request.messageLimit }

        assertTrue(vm.confirmMessageLocation(request))
        assertEquals(request, vm.pendingScrollMessage.value)
        coVerify(exactly = 2) { fixture.messages.getMessageLocation(PARENT, "target") }
        coVerify(exactly = 1) { fixture.messages.countMessagesFromTimestamp(PARENT, 10) }
        vm.consumePendingScroll(request)
        assertNull(vm.pendingScrollMessage.value)
        assertNull(vm.messageLocationFailure.value)
        assertFalse(vm.confirmMessageLocation(request))
        coVerify(exactly = 2) { fixture.messages.getMessageLocation(PARENT, "target") }
    }

    @Test
    fun confirmRejectsATargetDeletedAfterPreparationAndClearsPending() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("target"))
        target("target")
        val scope = startNavigation()
        vm.openNavigationAnchor(scope, "target")
        val request = awaitPrepared("target")
        locations.remove(PARENT to "target")

        assertFalse(vm.confirmMessageLocation(request))

        assertNull(vm.pendingScrollMessage.value)
        assertEquals(request, vm.messageLocationFailure.value)
        coVerify(exactly = 2) { fixture.messages.getMessageLocation(PARENT, "target") }
    }

    @Test
    fun confirmRejectsATargetWhoseDatabaseGenerationChangedAfterPreparation() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("target"))
        target("target")
        val scope = startNavigation()
        vm.openNavigationAnchor(scope, "target")
        val request = awaitPrepared("target")
        target("target", generation = 1)

        assertFalse(vm.confirmMessageLocation(request))

        assertNull(vm.pendingScrollMessage.value)
        assertEquals(request, vm.messageLocationFailure.value)
        assertEquals(0L, request.generation)
    }

    @Test
    fun latestLocationWinsAndNeitherOldConsumptionNorOldFailureCanClearIt() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("old", 100), anchor("new", 200))
        target("old", timestamp = 100, count = 500)
        target("new", timestamp = 200, count = 40)
        val gate = LocationGate(requireNotNull(locations[PARENT to "old"]))
        coEvery { fixture.messages.getMessageLocation(PARENT, "old") } coAnswers { gate.lookup() }
        val scope = startNavigation()
        vm.openNavigationAnchor(scope, "old")
        val oldRequest = requireNotNull(vm.pendingScrollMessage.value)
        val oldJob = locationJob()
        try {
            awaitEntered(gate)
            vm.openNavigationAnchor(scope, "new")
            val current = awaitPrepared("new")
            assertTrue(current.requestId > oldRequest.requestId)
            vm.consumePendingScroll(oldRequest)
            vm.failMessageLocation(oldRequest)
            assertEquals(current, vm.pendingScrollMessage.value)

            gate.release()
            oldJob.join()
            runCurrent()

            assertEquals(current, vm.pendingScrollMessage.value)
            assertEquals(45, current.messageLimit)
            assertEquals(45, vm.messagesState.first { it.sessionId == PARENT && it.limit == 45 }.limit)
            assertNull(vm.messageLocationFailure.value)
        } finally {
            gate.release()
            oldJob.join()
        }
    }

    @Test
    fun consumingAnOldFailureDoesNotDismissANewerFailure() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("first"), anchor("second"))
        val scope = startNavigation()
        vm.openNavigationAnchor(scope, "first")
        val first = requireNotNull(vm.messageLocationFailure.first { it != null })
        vm.openNavigationAnchor(scope, "second")
        val second = requireNotNull(vm.messageLocationFailure.first { it?.messageId == "second" })

        vm.consumeMessageLocationFailure(first)
        vm.failMessageLocation(first)

        assertEquals(second, vm.messageLocationFailure.value)
        assertNull(vm.pendingScrollMessage.value)
        vm.consumeMessageLocationFailure(second)
        assertNull(vm.messageLocationFailure.value)
    }

    @Test
    fun sessionAbaDuringNonCooperativeIoRejectsTheOldResultEvenWhenTheSessionIdMatchesAgain() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("old"))
        target("old", count = 500)
        val gate = LocationGate(requireNotNull(locations[PARENT to "old"]))
        coEvery { fixture.messages.getMessageLocation(PARENT, "old") } coAnswers { gate.lookup() }
        val originalScope = startNavigation()
        vm.openNavigationAnchor(originalScope, "old")
        val request = requireNotNull(vm.pendingScrollMessage.value)
        val job = locationJob()
        try {
            awaitEntered(gate)
            vm.selectSession(CHILD)
            runCurrent()
            vm.selectSession(PARENT)
            runCurrent()
            val currentScope = requireNotNull(vm.navigationScope.value)
            assertEquals(originalScope.sessionId, currentScope.sessionId)
            assertTrue(currentScope.revision > originalScope.revision)
            assertFalse(vm.isNavigationScopeCurrent(originalScope))

            gate.release()
            job.join()
            runCurrent()

            assertNull(vm.pendingScrollMessage.value)
            assertNull(vm.messageLocationFailure.value)
            assertFalse(vm.isMessageLocationCurrent(request))
            assertFalse(vm.confirmMessageLocation(request))
            assertEquals(30, vm.messagesState.first { it.sessionId == PARENT && it.loaded }.limit)
        } finally {
            gate.release()
            job.join()
        }
    }

    @Test
    fun workspaceSwitchDuringNonCooperativeIoCannotPublishThePreviousWorkspacesLocation() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("old"))
        target("old", count = 500)
        val gate = LocationGate(requireNotNull(locations[PARENT to "old"]))
        coEvery { fixture.messages.getMessageLocation(PARENT, "old") } coAnswers { gate.lookup() }
        val originalScope = startNavigation()
        vm.openNavigationAnchor(originalScope, "old")
        val request = requireNotNull(vm.pendingScrollMessage.value)
        val job = locationJob()
        try {
            awaitEntered(gate)
            vm.setWorkspace(OTHER_WORKSPACE, "other-selection")
            vm.selectSession(FOREIGN)
            runCurrent()
            val currentScope = requireNotNull(vm.navigationScope.value)
            assertEquals(OTHER_WORKSPACE, currentScope.workspace)
            assertEquals(FOREIGN, currentScope.sessionId)

            gate.release()
            job.join()
            runCurrent()

            assertNull(vm.pendingScrollMessage.value)
            assertNull(vm.messageLocationFailure.value)
            assertFalse(vm.isMessageLocationCurrent(request))
            assertEquals(30, vm.messagesState.first { it.sessionId == FOREIGN && it.loaded }.limit)
        } finally {
            gate.release()
            job.join()
        }
    }

    @Test
    fun generationChangeDuringIoRejectsAndClearsTheOldUnpreparedLocation() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("old"))
        target("old", count = 500)
        val gate = LocationGate(requireNotNull(locations[PARENT to "old"]))
        coEvery { fixture.messages.getMessageLocation(PARENT, "old") } coAnswers { gate.lookup() }
        val scope = startNavigation()
        vm.openNavigationAnchor(scope, "old")
        val request = requireNotNull(vm.pendingScrollMessage.value)
        val job = locationJob()
        try {
            awaitEntered(gate)
            val nextGeneration = fixture.sessionRows.getValue(PARENT).copy(executionGeneration = 1)
            fixture.sessionRows[PARENT] = nextGeneration
            sessionStates.getValue(PARENT).value = nextGeneration
            vm.currentSessionState.first { it?.executionGeneration == 1L }
            runCurrent()
            assertFalse(vm.isMessageLocationCurrent(request))

            gate.release()
            job.join()
            runCurrent()

            assertNull(vm.pendingScrollMessage.value)
            assertFalse(vm.confirmMessageLocation(request))
            assertEquals(30, vm.messagesState.first { it.sessionId == PARENT && it.loaded }.limit)
        } finally {
            gate.release()
            job.join()
        }
    }

    @Test
    fun aPreparedRequestCannotBeConfirmedAfterSelectingAwayAndBackToTheSameSession() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("target"))
        target("target")
        val originalScope = startNavigation()
        vm.openNavigationAnchor(originalScope, "target")
        val request = awaitPrepared("target")

        vm.selectSession(CHILD)
        runCurrent()
        vm.selectSession(PARENT)
        runCurrent()

        assertNotEquals(originalScope, vm.navigationScope.value)
        assertNull(vm.pendingScrollMessage.value)
        assertFalse(vm.confirmMessageLocation(request))
        coVerify(exactly = 1) { fixture.messages.getMessageLocation(PARENT, "target") }
    }

    @Test
    fun searchHitCreatesANewSelectionRevisionAndUsesTheSameLightweightLocationPath() = runTest(dispatcher, timeout = 20.seconds) {
        val originalScope = startNavigation()
        target("same-session-target", timestamp = 200, count = 35)
        target("search-target", sessionId = CHILD, timestamp = 300, count = 65)

        vm.openChatSearchHit(ChatSearchHit(PARENT, "Parent", "same-session-target", "match", 200))
        val sameSession = awaitPrepared("same-session-target")
        assertEquals(originalScope.sessionId, sameSession.scope.sessionId)
        assertTrue(sameSession.scope.revision > originalScope.revision)
        assertEquals(40, sameSession.messageLimit)
        vm.consumePendingScroll(sameSession)

        vm.openChatSearchHit(ChatSearchHit(CHILD, "Child", "search-target", "match", 300))
        val request = awaitPrepared("search-target")

        assertEquals(CHILD, vm.currentSessionId.value)
        assertEquals(CHILD, request.scope.sessionId)
        assertEquals(WORKSPACE, request.scope.workspace)
        assertTrue(request.scope.revision > sameSession.scope.revision)
        assertEquals(70, request.messageLimit)
        assertFalse(vm.isNavigationScopeCurrent(originalScope))
        coVerify(exactly = 1) { fixture.messages.getMessageLocation(PARENT, "same-session-target") }
        coVerify(exactly = 1) { fixture.messages.countMessagesFromTimestamp(PARENT, 200) }
        coVerify(exactly = 1) { fixture.messages.getMessageLocation(CHILD, "search-target") }
        coVerify(exactly = 1) { fixture.messages.countMessagesFromTimestamp(CHILD, 300) }
        coVerify(exactly = 0) { fixture.messages.getMessageById(any()) }
    }

    @Test
    fun foreignWorkspaceSessionsAndSearchHitsAreRejectedBeforeReadingTheirLocations() = runTest(dispatcher, timeout = 20.seconds) {
        anchors().value = listOf(anchor("target"))
        target("target")
        val scope = startNavigation()
        coEvery { fixture.chatSessions.getById(PARENT) } returns fixture.sessionRows.getValue(PARENT).copy(workspacePath = OTHER_WORKSPACE)

        vm.openNavigationAnchor(scope, "target")
        val request = requireNotNull(vm.pendingScrollMessage.value)
        val failure = vm.messageLocationFailure.first { it != null }

        assertEquals(request, failure)
        assertNull(vm.pendingScrollMessage.value)
        vm.consumeMessageLocationFailure(request)
        target("foreign-target", sessionId = FOREIGN, count = 100)
        vm.openChatSearchHit(ChatSearchHit(FOREIGN, "Foreign", "foreign-target", "match", 10))
        locationJob().join()
        runCurrent()

        assertEquals(PARENT, vm.currentSessionId.value)
        assertEquals(scope, vm.navigationScope.value)
        assertNull(vm.pendingScrollMessage.value)
        assertEquals("foreign-target", vm.messageLocationFailure.value?.messageId)
        coVerify(exactly = 0) { fixture.messages.getMessageLocation(any(), any()) }
        coVerify(exactly = 0) { fixture.messages.countMessagesFromTimestamp(any(), any()) }
    }

    private fun anchors(sessionId: String = PARENT): MutableStateFlow<List<UserMessageAnchor>> =
        anchorRows.getOrPut(sessionId) { MutableStateFlow(emptyList()) }

    private fun target(
        id: String,
        sessionId: String = PARENT,
        timestamp: Long = 10,
        count: Int = 0,
        generation: Long = 0
    ) {
        locations[sessionId to id] = MessageLocation(id, timestamp, generation)
        counts[sessionId to timestamp] = count
    }

    private suspend fun TestScope.startNavigation(): ChatNavigationScope {
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.navigationState.collect {} }
        vm.setWorkspace(WORKSPACE, SELECTION)
        vm.selectSession(PARENT)
        runCurrent()
        val scope = requireNotNull(vm.navigationScope.value)
        vm.currentSessionState.first { it?.id == PARENT }
        awaitNavigation(scope)
        return scope
    }

    private suspend fun awaitNavigation(
        scope: ChatNavigationScope,
        predicate: (ChatNavigationState) -> Boolean = { true }
    ): ChatNavigationState = vm.navigationState.first { it.scope == scope && !it.loading && predicate(it) }

    private suspend fun awaitPrepared(messageId: String): ChatMessageLocationRequest =
        requireNotNull(vm.pendingScrollMessage.first { it != null && it.messageId == messageId && it.prepared })

    private fun locationJob(): Job = AIAgentViewModel::class.java.getDeclaredField("messageLocationJob").run {
        isAccessible = true
        get(vm) as Job
    }

    private suspend fun TestScope.awaitEntered(gate: LocationGate) {
        runCurrent()
        gate.entered.await()
    }

    private fun anchor(
        id: String,
        timestamp: Long = 10,
        preview: String = "Question",
        background: Boolean = false
    ) = UserMessageAnchor(id, timestamp, preview, hasMorePreview = false, isBackgroundNotification = background)

    private fun notification(kind: AgentNotificationKind, id: String, message: String = "system detail") =
        PendingNotification(kind, id, id, NotificationOutcome.COMPLETED, message = message, eventId = "event-$id")

    private fun row(id: String, workspace: String = WORKSPACE) = ChatSessionEntity(
        id, id, 1, 2, workspacePath = workspace, providerId = "provider", model = "model"
    )

    private class LocationGate(private val result: MessageLocation) {
        val entered = CompletableDeferred<Unit>()
        private val release = CountDownLatch(1)

        fun lookup(): MessageLocation {
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS)) { "location lookup gate timed out" }
            return result
        }

        fun release() {
            release.countDown()
        }
    }

    private companion object {
        const val WORKSPACE = "/work"
        const val OTHER_WORKSPACE = "/other"
        const val SELECTION = "navigation-selection"
        const val FOREIGN = "foreign"
        const val CREATED = "created-navigation-session"
    }
}
