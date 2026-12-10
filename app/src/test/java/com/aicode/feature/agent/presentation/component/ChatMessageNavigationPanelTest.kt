package com.aicode.feature.agent.presentation.component

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import com.aicode.R
import com.aicode.core.theme.AIEditorTheme
import com.aicode.feature.agent.data.local.dao.MessageLocation
import com.aicode.feature.agent.data.local.dao.UserMessageAnchor
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.domain.container.chroot.ChrootWriteReviews
import com.aicode.feature.agent.domain.notification.AgentNotificationFormatter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.NotificationOutcome
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.presentation.AgentUIState
import com.aicode.feature.agent.presentation.ChatMessageLocationRequest
import com.aicode.feature.agent.presentation.SubAgentInteractionFacts
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.CHILD
import com.aicode.feature.agent.presentation.SubAgentViewModelQueueFixture.Companion.PARENT
import com.aicode.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX
import com.aicode.feature.filepreview.data.PreviewSourceFactory
import com.aicode.feature.filepreview.presentation.FilePreviewViewModel
import com.aicode.feature.plugin.presentation.PluginTipManager
import com.aicode.feature.plugin.presentation.PluginTipsViewModel
import com.aicode.feature.terminal.domain.TaskKeepaliveController
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], qualifiers = "en-rUS-w400dp-h800dp", application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@OptIn(InternalComposeUiApi::class, ExperimentalCoroutinesApi::class)
class ChatMessageNavigationPanelTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var fixture: SubAgentViewModelQueueFixture
    private val vm get() = fixture.viewModel
    private val records = ConcurrentHashMap<String, MutableStateFlow<List<AgentMessageEntity>>>()
    private val windowOpen = MutableStateFlow(false)
    private val anchors = ConcurrentHashMap<String, MutableStateFlow<List<UserMessageAnchor>>>()
    private val locations = ConcurrentHashMap<Pair<String, String>, MessageLocation>()
    private val timestampCounts = ConcurrentHashMap<Pair<String, Long>, Int>()
    private val locationReads = CopyOnWriteArrayList<Pair<String, String>>()
    private val pageReads = CopyOnWriteArrayList<Pair<String, Int>>()
    private val requests = CopyOnWriteArrayList<ChatMessageLocationRequest>()
    private val failures = CopyOnWriteArrayList<ChatMessageLocationRequest>()
    private val holdParentCount = AtomicBoolean(false)
    private val parentCountEntered = CompletableDeferred<Unit>()
    private val parentCountRelease = CompletableDeferred<Unit>()
    private val parentCountReturned = CompletableDeferred<Unit>()
    private val providerCreations = AtomicLong()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        mockkObject(TaskKeepaliveController)
        every { TaskKeepaliveController.acquire(any(), any(), any(), any()) } returns false
        every { TaskKeepaliveController.release(any(), any()) } just Runs
        fixture = SubAgentViewModelQueueFixture(
            ApplicationProvider.getApplicationContext<Context>(),
            configureBeforeStart = {
                every { messages.getMessagesBySessionPaged(any(), any()) } answers {
                    val sessionId = firstArg<String>()
                    val limit = secondArg<Int>()
                    pageReads += sessionId to limit
                    val rows = records.getOrPut(sessionId) { MutableStateFlow(emptyList()) }
                    if (sessionId == PARENT) kotlinx.coroutines.flow.combine(rows, windowOpen) { values, open ->
                        values.takeLast(if (open) limit else minOf(limit, 29))
                    } else rows.map { it.takeLast(limit) }
                }
                every { messages.getUserMessageAnchors(any(), any()) } answers {
                    anchors.getOrPut(firstArg()) { MutableStateFlow(emptyList()) }
                }
                every { messages.getToolMessagesBySession(any()) } returns flowOf(emptyList())
                every { dependencies.todoItemDao.getBySession(any()) } returns flowOf(emptyList())
                every { interactionReader.summaryFacts(any()) } returns
                    flowOf(SubAgentInteractionFacts(emptyList(), emptyList(), emptyList()))
                coEvery { messages.getMessageLocation(any(), any()) } coAnswers {
                    val key = firstArg<String>() to secondArg<String>()
                    locationReads += key
                    locations[key]
                }
                coEvery { messages.countMessagesFromTimestamp(any(), any()) } coAnswers {
                    val sessionId = firstArg<String>()
                    val timestamp = secondArg<Long>()
                    if (sessionId == PARENT && holdParentCount.get()) {
                        parentCountEntered.complete(Unit)
                        parentCountRelease.await()
                        parentCountReturned.complete(Unit)
                    }
                    timestampCounts[sessionId to timestamp] ?: 0
                }
            }
        )
        ShadowToast.reset()
    }

    @After
    fun tearDown() {
        try {
            parentCountRelease.complete(Unit)
            if (::fixture.isInitialized) fixture.close()
            dispatcher.scheduler.runCurrent()
        } finally {
            unmockkObject(TaskKeepaliveController)
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aNewPageWithOnlyFilteredRowsStillCommitsThePendingLocationWhenVisibleRowsAreEqual() =
        runTest(dispatcher, timeout = 30.seconds) {
            val users = userRows(PARENT, "equal", 30, sharedTimestamp = 100)
            val emptyPrefix = List(5) { index ->
                AgentMessageEntity("empty-$index", PARENT, "ASSISTANT", "\n\t ", index.toLong())
            }
            install(PARENT, emptyPrefix + users)
            val target = users[5]
            timestampCounts[PARENT to target.timestamp] = 30
            renderPanel {
                awaitCondition("initial panel bottom") { isVisibleText(users.last().content) && !isVisibleText(target.content) }
                windowOpen.value = true
                val before = vm.messagesState.first {
                    it.sessionId == PARENT && it.loaded && it.limit == 30 && it.messages.size == 30
                }
                awaitCondition("full thirty-row window at bottom") { isVisibleText(users.last().content) && !isVisibleText(target.content) }
                frames(4)
                assertEquals(30, vm.messagesState.value.limit)
                assertFalse(isVisibleText(target.content))

                seek(5)
                awaitCondition("equal visible page location consumed") {
                    vm.messagesState.value.limit == 35 && vm.pendingScrollMessage.value == null &&
                        rangeCurrent() == 5f && isVisibleText(target.content)
                }
                val prepared = requests.first { it.messageId == target.id && it.prepared }

                assertEquals(35, prepared.messageLimit)
                assertEquals(before.messages, vm.messagesState.value.messages)
                assertEquals(35, vm.messagesState.value.limit)
                assertTrue(pageReads.contains(PARENT to 35))
                assertEquals(2, locationReads.count { it == PARENT to target.id })
                assertTargetInBody(target.content)
                assertNoLocationFailures()
                coVerify(exactly = 0) { fixture.messages.getMessageById(any()) }
                coVerify(exactly = 0) { fixture.messages.insert(any()) }
            }
        }

    @Test
    fun locatingAUserNotificationCarrierExpandsItsCollapsedTurnAndScrollsToTheSyntheticRow() =
        runTest(dispatcher, timeout = 30.seconds) {
            val history = userRows(PARENT, "notice", 10)
            val carrier = AgentMessageEntity(
                "user-notification-carrier", PARENT, "USER",
                "$BACKGROUND_NOTIFICATION_PREFIX carrier data", 1_002
            )
            val start = AgentMessageEntity("notice-turn-start", PARENT, "USER", "Original request", 1_000)
            val middle = AgentMessageEntity("notice-process", PARENT, "ASSISTANT", "Intermediate work", 1_001)
            val result = AgentMessageEntity("notice-result", PARENT, "ASSISTANT", "Finished result", 1_003)
            val tail = userRows(PARENT, "notice-after", 10, timestampStart = 2_000)
            install(PARENT, history + listOf(start, middle, carrier, result) + tail)
            val noticeText = "User follow-up target"
            val seq = fixture.notifications.enqueue(PARENT, PendingNotification(
                AgentNotificationKind.USER_MESSAGE, "user-source", "User", NotificationOutcome.COMPLETED,
                message = noticeText, eventId = "panel-user-notification"
            ))
            every { fixture.recoveryRepository.observeNotificationInputMessageIds(PARENT) } returns
                flowOf(mapOf(seq to carrier.id))
            val turn = turnKeyOf(start.id)
            vm.setTurnExpanded(turn, false)
            renderPanel {
                awaitCondition("notification directory") {
                    navigationMarkerIndex(carrier.id) >= 0 && isVisibleText(tail.last().content)
                }
                val markerIndex = navigationMarkerIndex(carrier.id)
                val sourceMessages = vm.messagesState.value.messages
                val timeline = vm.chatNotificationTimeline.value.second
                val sourceEvent = timeline.single { it.entry.seq == seq }
                assertEquals(carrier.id, sourceEvent.sourceMessageId)
                assertTrue(sourceEvent.entry.createdAt > tail.last().timestamp)
                val resolvedKeys = reconcileTurnKeys(sourceMessages, emptyMap(), PARENT)
                val base = buildChatItems(sourceMessages, mapOf(turn to false), sessionId = PARENT, turnKeys = resolvedKeys)
                val sourceHeader = base.single { it.turnHeader?.key == turn }
                assertEquals(turn, sourceHeader.turnProcess.single { it.message.id == carrier.id }.chatTurnKey)
                val expandedTree = projectChatNotificationItems(
                    buildChatItems(sourceMessages, mapOf(turn to true), sessionId = PARENT, turnKeys = resolvedKeys),
                    sourceMessages, timeline, emptyList(), emptyMap()
                )
                val synthetic = expandedTree.single { it.turnHeader?.key == turn }.turnProcess
                    .single { carrier.id in it.navigationMessageIds }
                assertEquals("chat-notification:panel-user-notification", synthetic.key)
                assertEquals(turn, synthetic.chatTurnKey)
                val projected = projectSubAgentGroup(flattenChatProcesses(expandedTree), PARENT)
                val targetIndex = findSubAgentGroupMessageIndex(projected, carrier.id)
                assertEquals(synthetic.key, projected.lazyKeyAt(targetIndex))
                assertTrue(targetIndex < projected.lazyIndexOfKey(tail.first().id))
                assertEquals(11, markerIndex)
                assertEquals(markerIndex, chatNavigationMarkerIndices(vm.navigationState.value.markers, projected)[targetIndex])
                assertEquals(false, vm.turnExpansionOverrides[turn])
                assertTrue(taggedText("chat_notification_detail", noticeText).isEmpty())

                seek(markerIndex)
                awaitCondition("synthetic notification location consumed") {
                    vm.pendingScrollMessage.value == null && vm.turnExpansionOverrides[turn] == true &&
                        taggedText("chat_notification_detail", noticeText).any(::isVisible) &&
                        rangeCurrent() == markerIndex.toFloat()
                }

                val prepared = requests.first { it.messageId == carrier.id && it.prepared }
                assertEquals(carrier.id, prepared.messageId)
                assertEquals(true, vm.turnExpansionOverrides[turn])
                assertEquals(markerIndex.toFloat(), rangeCurrent())
                val details = taggedText("chat_notification_detail", noticeText)
                assertEquals(1, details.size)
                assertTargetInBody(details.single())
                assertFalse(texts().any { it == carrier.content })
                assertNoLocationFailures()
                assertEquals(2, locationReads.count { it == PARENT to carrier.id })
            }
        }

    @Test
    fun switchingSessionsBeforeTheLocationLayoutFrameFencesTheOldScrollAndKeepsTheNewPendingRequest() =
        runTest(dispatcher, timeout = 30.seconds) {
            val parentRows = userRows(PARENT, "frame-parent", 24)
            val childRows = userRows(CHILD, "frame-child", 24, timestampStart = 2_000)
            install(PARENT, parentRows)
            install(CHILD, childRows)
            val oldTarget = parentRows[5]
            val newTarget = childRows[7]
            renderPanel {
                awaitCondition("parent starts at bottom") {
                    isVisibleText(parentRows.last().content) && appliedSession() == PARENT
                }
                assertFalse(isVisibleText(oldTarget.content))
                holdParentCount.set(true)

                seek(5)
                runCurrent()
                parentCountEntered.await()
                val unprepared = requireNotNull(vm.pendingScrollMessage.value)
                assertFalse(unprepared.prepared)
                awaitCondition("unprepared request applied") {
                    appliedSession() == PARENT && appliedRequest() == unprepared
                }
                val unpreparedVersion = compositionVersion()
                parentCountRelease.complete(Unit)
                parentCountReturned.await()
                val old = requireNotNull(vm.pendingScrollMessage.first {
                    it != null && it.messageId == oldTarget.id && it.prepared
                })
                frame()
                assertTrue(compositionVersion() > unpreparedVersion)
                assertEquals(PARENT, appliedSession())
                assertEquals(old, appliedRequest())
                assertTrue("Prepared location must wait for the next layout frame", clockHasAwaiters())
                assertEquals(1, locationReads.count { it == PARENT to oldTarget.id })
                assertTrue(vm.isMessageLocationCurrent(old))

                vm.selectSession(CHILD)
                runCurrent()
                val childScope = requireNotNull(vm.navigationScope.value)
                vm.navigationState.first { it.scope == childScope && !it.loading && it.markers.size == childRows.size }
                vm.openNavigationAnchor(childScope, newTarget.id)
                val latest = requireNotNull(vm.pendingScrollMessage.first {
                    it != null && it.messageId == newTarget.id && it.prepared
                })
                assertTrue(latest.requestId > old.requestId)
                vm.consumePendingScroll(old)
                assertEquals(latest, vm.pendingScrollMessage.value)
                assertEquals(1, locationReads.count { it == PARENT to oldTarget.id })

                awaitCondition("new session target positioned") {
                    vm.pendingScrollMessage.value == null && rangeCurrent() == 7f && isVisibleText(newTarget.content)
                }

                assertFalse(vm.isMessageLocationCurrent(old))
                assertEquals(CHILD, vm.navigationScope.value?.sessionId)
                assertEquals(1, locationReads.count { it == PARENT to oldTarget.id })
                assertEquals(2, locationReads.count { it == CHILD to newTarget.id })
                assertFalse(isVisibleText(oldTarget.content))
                assertTargetInBody(newTarget.content)
                assertNoLocationFailures()
            }
        }

    @Test
    fun anExplicitNavigationDuringStreamingStaysAtTheTargetWhenTheActiveTailGrows() =
        runTest(dispatcher, timeout = 30.seconds) {
            val users = userRows(PARENT, "running", 20)
            val tail = AgentMessageEntity(
                "running-answer", PARENT, "ASSISTANT", "Active result\n" + "tail line\n".repeat(12), 2_000
            )
            install(PARENT, users + tail)
            fixture.agentStates.value = mapOf(PARENT to AgentUIState.Streaming)
            val target = users[5]
            renderPanel {
                awaitCondition("running panel follows the last turn") {
                    vm.agentState.value is AgentUIState.Streaming && rangeCurrent()?.let { it > 5f } == true &&
                        !isVisibleText(target.content)
                }
                assertFalse(isVisibleText(target.content))

                seek(5)
                awaitCondition("running panel navigates to earlier turn") {
                    vm.pendingScrollMessage.value == null && rangeCurrent() == 5f && isVisibleText(target.content)
                }
                val originalY = visibleText(target.content).boundsInRoot.top
                assertTargetInBody(target.content)

                var tailRows = listOf(tail)
                var previousRowCount = renderedRowCount()
                repeat(3) { step ->
                    val growth = tail.copy(
                        id = "running-answer-$step", timestamp = tail.timestamp + step + 1,
                        content = "New active result $step\n" + "new tail line $step\n".repeat((step + 1) * 14)
                    )
                    tailRows = tailRows + growth
                    records.getValue(PARENT).value = users + tailRows
                    vm.messagesState.first { state -> state.messages.any { it.id == growth.id && it.content == growth.content } }
                    awaitCondition("grown active tail layout $step") {
                        renderedRowCount() == previousRowCount + 1 && renderedIndex(growth.id) >= 0 &&
                            renderedIndex(CHAT_ACTIVE_TAIL_KEY) == renderedRowCount() - 1
                    }
                    assertEquals(previousRowCount + 1, renderedRowCount())
                    assertEquals(renderedRowCount() - 2, renderedIndex(growth.id))
                    previousRowCount = renderedRowCount()
                    frames(12)

                    assertEquals(5f, rangeCurrent())
                    assertTrue(abs(visibleText(target.content).boundsInRoot.top - originalY) <= 1f)
                    assertTargetInBody(target.content)
                    assertFalse(isVisibleText(users.last().content))
                    assertNull(vm.pendingScrollMessage.value)
                    assertNoLocationFailures()
                }
                assertEquals(2, locationReads.count { it == PARENT to target.id })
            }
        }

    @Test
    fun rtlPanelReservesThePhysicalRightStripAndLocatesTheCorrectMessageWithoutOverlap() =
        runTest(dispatcher, timeout = 30.seconds) {
            val users = userRows(PARENT, "rtl-panel", 24)
            install(PARENT, users)
            val target = users[5]
            renderPanel(layoutDirection = LayoutDirection.Rtl) {
                awaitCondition("rtl panel starts at bottom") { isVisibleText(users.last().content) }
                assertFalse(isVisibleText(target.content))

                seek(5)
                awaitCondition("rtl target positioned") {
                    vm.pendingScrollMessage.value == null && rangeCurrent() == 5f && isVisibleText(target.content)
                }
                val strip = navigatorBounds()
                val viewport = nodes().single { it.config.contains(SemanticsActions.ScrollToIndex) }.boundsInRoot
                val row = messageRowBounds(target.content)

                assertTrue(strip.left > viewport.center.x)
                assertEquals(viewport.right - 8f, strip.right, 1f)
                assertTrue(strip.top >= viewport.top && strip.bottom <= viewport.bottom)
                assertTrue("Message row overlaps the right navigator: $row / $strip", row.right <= strip.left)
                assertTargetInBody(target.content)
                assertEquals(PARENT, vm.navigationScope.value?.sessionId)
                assertEquals(WORKSPACE, vm.navigationScope.value?.workspace)
                assertEquals(2, locationReads.count { it == PARENT to target.id })
                assertNoLocationFailures()
            }
        }

    @Test
    fun aMixedUserAndSubAgentCarrierExpandsItsUserRowInsteadOfConsumingTheCapsuleFallback() =
        runTest(dispatcher, timeout = 30.seconds) {
            val userText = "Mixed carrier user target"
            val userNotice = PendingNotification(
                AgentNotificationKind.USER_MESSAGE, "mixed-user-source", "User", NotificationOutcome.COMPLETED,
                message = userText, eventId = "mixed-panel-user"
            )
            val childNotice = PendingNotification(
                AgentNotificationKind.SUBAGENT, CHILD, "Mixed worker", NotificationOutcome.COMPLETED,
                resultExcerpt = "Child review finished", eventId = "mixed-panel-child"
            )
            val history = userRows(PARENT, "mixed-before", 10)
            val root = AgentMessageEntity("mixed-root", PARENT, "USER", "Review with a worker", 1_000)
            val dispatch = AgentMessageEntity(
                "mixed-dispatch", PARENT, "TOOL",
                """{"status":"success","data":{"id":"child","state":"completed"}}""", 1_001,
                toolName = "task",
                toolArgs = """{"action":"create","agent":"reviewer","description":"Mixed worker","prompt":"Review the current result"}"""
            )
            val carrier = AgentMessageEntity(
                "mixed-user-carrier", PARENT, "USER",
                AgentNotificationFormatter.buildMessage(listOf(userNotice, childNotice)), 1_002
            )
            val result = AgentMessageEntity("mixed-result", PARENT, "ASSISTANT", "Review completed", 1_003)
            val tail = userRows(PARENT, "mixed-after", 10, timestampStart = 2_000)
            install(PARENT, history + listOf(root, dispatch, carrier, result) + tail)
            val userSeq = fixture.notifications.enqueue(PARENT, userNotice)
            val childSeq = fixture.notifications.enqueue(PARENT, childNotice)
            every { fixture.recoveryRepository.observeNotificationInputMessageIds(PARENT) } returns
                flowOf(mapOf(userSeq to carrier.id, childSeq to carrier.id))
            every { fixture.interactionReader.summaryFacts(PARENT) } returns flowOf(SubAgentInteractionFacts(
                emptyList(), listOf(fixture.sessionRows.getValue(CHILD)), emptyList()
            ))
            val turn = turnKeyOf(root.id)
            vm.setTurnExpanded(turn, false)
            renderPanel {
                awaitCondition("mixed carrier directory and owned child loaded") {
                    navigationMarkerIndex(carrier.id) >= 0 &&
                        vm.subAgentInteractionSummaries.value.first == PARENT &&
                        CHILD in vm.subAgentInteractionSummaries.value.second && isVisibleText(tail.last().content)
                }
                val sourceMessages = vm.messagesState.value.messages
                val parsed = parseSubAgentNotificationMetadata(carrier.content)
                assertEquals(setOf("user_message", "subagent"), parsed.mapNotNull { it.kind }.toSet())
                assertTrue(parsed.all { it.kind != null })
                assertEquals(CHILD, parsed.single { it.kind == "subagent" }.subSessionId)
                val marker = vm.navigationState.value.markers.single { it.messageId == carrier.id }
                assertEquals("Mixed carrier user…", marker.preview)
                val markerIndex = navigationMarkerIndex(carrier.id)
                assertEquals(11, markerIndex)
                val keys = reconcileTurnKeys(sourceMessages, emptyMap(), PARENT)
                val childTimeline = projectSubAgentTimeline(
                    sourceMessages, vm.subAgentInteractionSummaries.value.second.keys, PARENT
                )
                assertTrue(childTimeline.references.any {
                    it.kind == SubAgentTimelineReferenceKind.DISPATCH && it.subSessionId == CHILD &&
                        it.sourceRef.messageId == dispatch.id
                })
                assertTrue(childTimeline.references.any {
                    it.kind == SubAgentTimelineReferenceKind.NOTIFICATION && it.subSessionId == CHILD &&
                        it.sourceRef.messageId == carrier.id
                })
                val capsules = projectSubAgentTurnCapsules(childTimeline, keys, PARENT)
                val childCapsule = capsules.single()
                assertEquals(CHILD, childCapsule.capsule.subSessionId)
                assertEquals(turn, childCapsule.turnKey)
                assertTrue(childCapsule.carrierMessageIds.containsAll(setOf(dispatch.id, carrier.id)))
                val timeline = vm.chatNotificationTimeline.value.second
                assertEquals(setOf(userSeq, childSeq), timeline.map { it.entry.seq }.toSet())
                assertTrue(timeline.all { it.sourceMessageId == carrier.id })
                fun project(expanded: Boolean): Pair<List<ChatRenderItem>, SubAgentGroupProjection> {
                    val base = buildChatItems(sourceMessages, mapOf(turn to expanded), sessionId = PARENT, turnKeys = keys)
                    val notices = projectChatNotificationItems(base, sourceMessages, timeline, emptyList(), emptyMap())
                    val inserted = insertSubAgentTurnItems(flattenChatProcesses(notices), capsules, sourceMessages)
                    return notices to projectSubAgentGroup(inserted, PARENT)
                }
                val (collapsedTree, collapsed) = project(false)
                val hiddenUser = collapsedTree.single { it.turnHeader?.key == turn }.turnProcess
                    .single { carrier.id in it.navigationMessageIds }
                assertEquals(ChatNotificationTone.USER, hiddenUser.notification?.tone)
                assertEquals("chat-notification:mixed-panel-user", hiddenUser.key)
                assertEquals(turn, hiddenUser.chatTurnKey)
                assertFalse(collapsed.items.any { carrier.id in it.navigationMessageIds })
                assertEquals(-1, findChatMessageIndex(collapsed.items, carrier.id))
                val group = collapsed.groups.single { carrier.id in it.carrierMessageIds }
                val capsuleIndex = findSubAgentGroupMessageIndex(collapsed, carrier.id)
                assertTrue(capsuleIndex >= 0)
                assertEquals(group.key, collapsed.lazyKeyAt(capsuleIndex))
                val (_, expanded) = project(true)
                val aliasIndex = findSubAgentGroupMessageIndex(expanded, carrier.id)
                assertEquals(hiddenUser.key, expanded.lazyKeyAt(aliasIndex))
                assertEquals(markerIndex, chatNavigationMarkerIndices(vm.navigationState.value.markers, expanded)[aliasIndex])
                assertEquals(false, vm.turnExpansionOverrides[turn])
                assertTrue(taggedText("chat_notification_detail", userText).isEmpty())

                seek(markerIndex)
                awaitCondition("mixed user row expanded and positioned rather than capsule-only consumed") {
                    vm.turnExpansionOverrides[turn] == true && vm.pendingScrollMessage.value == null &&
                        rangeCurrent() == markerIndex.toFloat() &&
                        taggedText("chat_notification_detail", userText).any(::isVisible)
                }

                assertEquals(true, vm.turnExpansionOverrides[turn])
                assertEquals(markerIndex.toFloat(), rangeCurrent())
                val details = taggedText("chat_notification_detail", userText)
                assertEquals(1, details.size)
                assertTargetInBody(details.single())
                val prepared = requests.single { it.messageId == carrier.id && it.prepared }
                assertEquals(carrier.id, prepared.messageId)
                assertEquals(PARENT, prepared.scope.sessionId)
                assertEquals(WORKSPACE, prepared.scope.workspace)
                assertNull(vm.pendingScrollMessage.value)
                assertEquals(2, locationReads.count { it == PARENT to carrier.id })
                assertNoLocationFailures()
            }
        }

    private fun install(sessionId: String, rows: List<AgentMessageEntity>) {
        require(rows.all { it.sessionId == sessionId })
        records[sessionId] = MutableStateFlow(rows)
        val users = rows.filter { it.role == "USER" }
        anchors[sessionId] = MutableStateFlow(users.map { message ->
            val points = message.content.codePoints().limit(129).toArray()
            UserMessageAnchor(
                message.id, message.timestamp, String(points, 0, minOf(128, points.size)),
                points.size > 128, message.content.startsWith(BACKGROUND_NOTIFICATION_PREFIX)
            )
        })
        rows.forEach { message ->
            locations[sessionId to message.id] = MessageLocation(message.id, message.timestamp, 0)
            timestampCounts[sessionId to message.timestamp] = rows.count { it.timestamp >= message.timestamp }
        }
    }

    private fun userRows(sessionId: String, prefix: String, count: Int, timestampStart: Long = 100, sharedTimestamp: Long? = null) =
        List(count) { index ->
            AgentMessageEntity(
                "$prefix-$index", sessionId, "USER", "$prefix target $index\nSecond line $index\nThird line $index",
                sharedTimestamp ?: timestampStart + index
            )
        }

    private suspend fun TestScope.renderPanel(
        layoutDirection: LayoutDirection = LayoutDirection.Ltr,
        inspect: suspend PanelUi.() -> Unit
    ) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
        val activity = controller.get()
        val view = ComposeView(activity)
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val runner = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler) + clock) {
            recomposer.runRecomposeAndApplyChanges()
        }
        val pluginOwner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
        val tips = PluginTipsViewModel(PluginTipManager(), mockk(), mockk())
        val previewSources = mockk<PreviewSourceFactory>()
        every { previewSources.close() } just Runs
        coEvery { previewSources.open(any(), any()) } throws AssertionError("Chat navigation must not open a file preview")
        val preview = FilePreviewViewModel(previewSources)
        val writeReview = ChrootWriteReviewViewModel(ChrootWriteReviews())
        val pluginProvider = ViewModelProvider(pluginOwner, object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val instance = when (modelClass) {
                    PluginTipsViewModel::class.java -> tips
                    FilePreviewViewModel::class.java -> preview
                    ChrootWriteReviewViewModel::class.java -> writeReview
                    else -> error("Unexpected panel ViewModel: ${modelClass.name}")
                }
                providerCreations.incrementAndGet()
                return modelClass.cast(instance)!!
            }
        })
        assertTrue(pluginProvider[PluginTipsViewModel::class.java] === tips)
        assertTrue(pluginProvider[FilePreviewViewModel::class.java] === preview)
        assertTrue(pluginProvider[ChrootWriteReviewViewModel::class.java] === writeReview)
        assertEquals(3L, providerCreations.get())
        val failureObserver = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.messageLocationFailure.collect { if (it != null) failures += it }
        }
        val requestObserver = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.pendingScrollMessage.collect { if (it != null) requests += it }
        }
        val looper = shadowOf(Looper.getMainLooper())
        var frameNumber = 0L
        var appliedRequest: ChatMessageLocationRequest? = null
        var appliedSession: String? = null
        var compositionVersion = 0L
        fun drainWithoutFrame() {
            Snapshot.sendApplyNotifications()
            runCurrent()
            Snapshot.sendApplyNotifications()
        }
        fun measure() {
            view.measure(View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            findRoot(view)?.measureAndLayoutForTest()
        }
        val ui = PanelUi(
            activity, view, frame = {
                looper.idleFor(Duration.ofMillis(16))
                testScheduler.advanceTimeBy(16)
                drainWithoutFrame()
                if (clock.hasAwaiters) clock.sendFrame(++frameNumber * 16_000_000L)
                drainWithoutFrame()
                measure()
                drainWithoutFrame()
            },
            clockHasAwaiters = { clock.hasAwaiters },
            appliedRequest = { appliedRequest },
            appliedSession = { appliedSession },
            compositionVersion = { compositionVersion }
        )
        try {
            vm.setWorkspace(WORKSPACE, "panel-navigation-selection")
            vm.selectSession(PARENT)
            runCurrent()
            vm.messagesState.first { it.sessionId == PARENT && it.loaded }
            view.setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            view.setParentCompositionContext(recomposer)
            view.setContent {
                CompositionLocalProvider(
                    LocalDensity provides Density(1f),
                    LocalLayoutDirection provides layoutDirection,
                    LocalChatAnimationsEnabled provides false,
                    LocalViewModelStoreOwner provides pluginOwner,
                ) {
                    val observedRequest = vm.pendingScrollMessage.collectAsStateWithLifecycle().value
                    val observedSession = vm.currentSessionId.collectAsStateWithLifecycle().value
                    AIEditorTheme(darkTheme = false) {
                        AIChatPanel(viewModel = vm, onOpenDrawer = {})
                    }
                    SideEffect {
                        appliedRequest = observedRequest
                        appliedSession = observedSession
                        compositionVersion++
                    }
                }
            }
            activity.setContentView(view, ViewGroup.LayoutParams(WIDTH, HEIGHT))
            ui.awaitCondition("real panel and navigator mounted") { ui.hasNavigator() }
            assertNotNull(findRoot(view))
            assertEquals(3L, providerCreations.get())
            assertTrue(pluginProvider[PluginTipsViewModel::class.java] === tips)
            assertTrue(pluginProvider[FilePreviewViewModel::class.java] === preview)
            assertTrue(pluginProvider[ChrootWriteReviewViewModel::class.java] === writeReview)
            ui.inspect()
            ui.assertNoLocationFailures()
        } finally {
            parentCountRelease.complete(Unit)
            view.disposeComposition()
            recomposer.cancel()
            runner.cancel()
            failureObserver.cancel()
            requestObserver.cancel()
            pluginOwner.viewModelStore.clear()
            runCurrent()
            controller.pause().stop().destroy()
            coVerify(exactly = 0) { previewSources.open(any(), any()) }
            verify(exactly = 1) { previewSources.close() }
        }
    }

    private inner class PanelUi(
        val activity: ComponentActivity,
        private val view: ComposeView,
        val frame: () -> Unit,
        val clockHasAwaiters: () -> Boolean,
        val appliedRequest: () -> ChatMessageLocationRequest?,
        val appliedSession: () -> String?,
        val compositionVersion: () -> Long,
    ) {
        fun nodes(): List<SemanticsNode> =
            findRoot(view)?.semanticsOwner?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
        fun texts() = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }
        private fun navigators() = nodes().filter {
            it.config.contains(SemanticsProperties.ProgressBarRangeInfo) &&
                activity.getString(R.string.chat_navigator_title) in
                it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        }
        fun hasNavigator() = navigators().isNotEmpty()
        private fun navigator() = navigators().single()
        fun navigatorBounds(): Rect = navigator().boundsInRoot
        fun messageRowBounds(text: String): Rect {
            val viewport = bodyBounds()
            var coordinates = visibleText(text).layoutInfo.coordinates
            var widest = visibleText(text).boundsInRoot
            while (coordinates.size.width < viewport.width) {
                val bounds = Rect(coordinates.localToRoot(Offset.Zero),
                    Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
                if (bounds.width > widest.width) widest = bounds
                coordinates = coordinates.parentLayoutCoordinates ?: break
            }
            assertTrue("No padded message row found: $widest / $viewport", widest.width > viewport.width / 2f)
            return widest
        }
        fun rangeCurrent(): Float? = navigators().singleOrNull()?.config
            ?.getOrNull(SemanticsProperties.ProgressBarRangeInfo)?.current
        fun frames(count: Int) = repeat(count) { frame() }
        fun seek(markerIndex: Int) {
            val action = requireNotNull(navigator().config.getOrNull(SemanticsActions.SetProgress)?.action)
            assertTrue(action(markerIndex.toFloat()))
        }
        fun navigationMarkerIndex(id: String) = vm.navigationState.value.markers.indexOfFirst { it.messageId == id }
        fun taggedText(tag: String, text: String): List<SemanticsNode> = nodes().filter {
            it.config.getOrNull(SemanticsProperties.TestTag) == tag &&
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { value -> value.text == text }
        }
        fun isVisible(node: SemanticsNode): Boolean {
            val bounds = node.boundsInRoot
            val viewport = bodyBounds()
            return bounds.width > 0f && bounds.height > 0f && bounds.overlaps(viewport)
        }
        fun isVisibleText(text: String) = nodes().any { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } && isVisible(node)
        }
        fun visibleText(text: String): SemanticsNode = nodes().single { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } && isVisible(node)
        }
        fun assertTargetInBody(text: String) = assertTargetInBody(visibleText(text))
        fun assertTargetInBody(node: SemanticsNode) {
            val bounds = node.boundsInRoot
            val viewport = bodyBounds()
            assertTrue("Target outside body: $bounds / $viewport", bounds.left >= viewport.left &&
                bounds.right <= viewport.right && bounds.top >= viewport.top && bounds.bottom <= viewport.bottom)
        }
        fun assertNoLocationFailures() {
            assertTrue("Location failures: $failures", failures.isEmpty())
            assertNull(vm.messageLocationFailure.value)
            assertFalse(ShadowToast.getTextOfLatestToast() == activity.getString(R.string.chat_navigator_target_unavailable))
        }
        suspend fun awaitCondition(label: String, condition: () -> Boolean) {
            val deadline = System.nanoTime() + REAL_WAIT_NANOS
            while (!condition() && System.nanoTime() < deadline) {
                frame()
                yield()
            }
            assertTrue("Timed out: $label; pending=${vm.pendingScrollMessage.value}; page=${vm.messagesState.value.limit}; " +
                "range=${rangeCurrent()}; appliedSession=${appliedSession()}; appliedRequest=${appliedRequest()}; " +
                "compositionVersion=${compositionVersion()}; failures=$failures", condition())
        }
        fun renderedRowCount(): Int = requireNotNull(listNode().config.getOrNull(SemanticsProperties.CollectionInfo)).rowCount
        fun renderedIndex(key: String): Int = requireNotNull(listNode().config.getOrNull(SemanticsProperties.IndexForKey)).invoke(key)
        private fun listNode(): SemanticsNode = nodes().single { it.config.contains(SemanticsActions.ScrollToIndex) }
        private fun bodyBounds(): Rect {
            val viewport = listNode().boundsInRoot
            val composer = nodes().single {
                it.config.getOrNull(SemanticsProperties.TestTag) == "chat_composer"
            }.boundsInRoot
            val editor = nodes().single { it.config.contains(SemanticsActions.SetText) }.boundsInRoot
            assertTrue("Composer boundary must include its outer background", composer.top <= editor.top)
            return Rect(viewport.left, viewport.top, viewport.right, minOf(viewport.bottom, composer.top))
        }
    }

    private companion object {
        const val WIDTH = 400
        const val HEIGHT = 800
        const val WORKSPACE = "/work"
        const val REAL_WAIT_NANOS = 5_000_000_000L

        fun findRoot(view: View): ViewRootForTest? {
            if (view is ViewRootForTest) return view
            if (view is ViewGroup) repeat(view.childCount) { findRoot(view.getChildAt(it))?.let { root -> return root } }
            return null
        }
    }
}
