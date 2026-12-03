package com.aicode.feature.agent.data.local.dao

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER
import com.aicode.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import java.util.concurrent.Executors

@RunWith(AndroidJUnit4::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ChatNavigationAnchorDaoTest {
    private lateinit var database: AgentDatabase
    private val queryExecutor = Executors.newSingleThreadExecutor()
    private val transactionExecutor = Executors.newSingleThreadExecutor()
    private val dao get() = database.agentMessageDao()
    private val sessions get() = database.chatSessionDao()

    @Before
    fun setUp() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), AgentDatabase::class.java
        ).allowMainThreadQueries()
            .setQueryExecutor(queryExecutor)
            .setTransactionExecutor(transactionExecutor)
            .build()
        sessions.upsert(session("session", 3))
        sessions.upsert(session("other", 7))
    }

    @After
    fun tearDown() {
        try {
            if (::database.isInitialized) database.close()
        } finally {
            queryExecutor.shutdownNow()
            transactionExecutor.shutdownNow()
        }
    }

    @Test
    fun anchorsCoverWholeHistoryBeyondRecentThirtyMessagePageAndStaySessionScoped() = runBlocking {
        val history = (1..75).map { message("user-$it", it.toLong()) }
        dao.insertAll(history + message("foreign", 100, "other"))

        val anchors = dao.getUserMessageAnchors("session").first()
        val page = dao.getMessagesBySessionPaged("session", 30).first()

        assertEquals(history.map { it.id }, anchors.map { it.id })
        assertEquals(history.map { it.timestamp }, anchors.map { it.timestamp })
        assertEquals(history.takeLast(30).map { it.id }, page.map { it.id })
        assertEquals(listOf("foreign"), dao.getUserMessageAnchors("other").first().map { it.id })
        assertTrue(dao.getUserMessageAnchors("missing").first().isEmpty())
    }

    @Test
    fun tiedTimestampsUseInsertionOrderForAnchorsAndNewestLimitedPage() = runBlocking {
        dao.insertAll(listOf(
            message("z-first", 10),
            message("y-second", 10),
            message("x-third", 10),
            message("w-fourth", 10),
            message("later", 20),
            message("earlier", 1),
            message("foreign-newest", 30, "other")
        ))
        val orderedIds = listOf("earlier", "z-first", "y-second", "x-third", "w-fourth", "later")

        assertEquals(orderedIds, dao.getUserMessageAnchors("session").first().map { it.id })
        assertEquals(orderedIds, dao.getMessagesBySessionPaged("session", 20).first().map { it.id })
        assertEquals(listOf("x-third", "w-fourth", "later"),
            dao.getMessagesBySessionPaged("session", 3).first().map { it.id })
        assertEquals(listOf("later"), dao.getMessagesBySessionPaged("session", 1).first().map { it.id })
        assertTrue(dao.getMessagesBySessionPaged("session", 0).first().isEmpty())
        assertTrue(dao.getMessagesBySessionPaged("missing", 3).first().isEmpty())

        val location = checkNotNull(dao.getMessageLocation("session", "z-first"))
        val requiredLimit = dao.countMessagesFromTimestamp("session", location.timestamp)
        assertEquals(5, requiredLimit)
        assertEquals(orderedIds.drop(1),
            dao.getMessagesBySessionPaged("session", requiredLimit).first().map { it.id })
    }

    @Test
    fun pagedLimitCountsEveryRoleWhileAnchorsContainOnlyUserRows() = runBlocking {
        dao.insertAll(listOf(
            message("z-user", 10),
            message("y-assistant", 10).copy(role = "ASSISTANT"),
            message("x-tool", 10).copy(role = "TOOL"),
            message("w-user", 10),
            message("foreign", 10, "other")
        ))

        assertEquals(listOf("z-user", "w-user"),
            dao.getUserMessageAnchors("session").first().map { it.id })
        assertEquals(listOf("x-tool", "w-user"),
            dao.getMessagesBySessionPaged("session", 2).first().map { it.id })
        assertEquals(4, dao.countMessagesFromTimestamp("session", 10))
    }

    @Test
    fun largeBodyAndAttachmentMetadataStayOutsideShortAnchorAndLocationProjections() = runBlocking {
        val oversizedLength = 2 * 1024 * 1024 + 257
        dao.insert(message("large", 20).copy(
            content = "p".repeat(oversizedLength),
            attachmentsJson = "[{\"fileName\":\"" + "a".repeat(oversizedLength) + "\"}]"
        ))

        assertEquals(listOf(UserMessageAnchor("large", 20, "p".repeat(128), true, false)),
            dao.getUserMessageAnchors("session").first())
        assertEquals(MessageLocation("large", 20, 3), dao.getMessageLocation("session", "large"))
    }

    @Test
    fun previewBoundariesUseUnicodeCodePointsRatherThanUtf16UnitsOrUtf8Bytes() = runBlocking {
        assertEquals(128, USER_MESSAGE_ANCHOR_PREVIEW_CODE_POINTS)
        val exactMixed = "界".repeat(127) + "😀"
        val exactCombining = "a\u0301".repeat(64)
        val bodies = listOf(
            "short" to "hello",
            "ascii-exact" to "a".repeat(128),
            "ascii-long" to "a".repeat(129),
            "mixed-exact" to exactMixed,
            "mixed-long" to (exactMixed + "尾"),
            "astral-exact" to "😀".repeat(128),
            "astral-long" to "😀".repeat(129),
            "combining-exact" to exactCombining,
            "combining-long" to (exactCombining + "z")
        )
        dao.insertAll(bodies.mapIndexed { index, (id, body) ->
            message(id, index.toLong()).copy(content = body)
        })

        val anchors = dao.getUserMessageAnchors("session").first()

        assertEquals(listOf(
            "hello", "a".repeat(128), "a".repeat(128), exactMixed, exactMixed,
            "😀".repeat(128), "😀".repeat(128), exactCombining, exactCombining
        ), anchors.map { it.preview })
        assertEquals(listOf(false, false, true, false, true, false, true, false, true),
            anchors.map { it.hasMorePreview })
        assertTrue(anchors.all { it.preview.codePointCount(0, it.preview.length) <= 128 })
    }

    @Test
    fun previewsPreserveWhitespaceAndEmptyAttachmentOnlyUserRowsForMainMapping() = runBlocking {
        val whitespace = " \t\n\r\u00A0\u2003"
        dao.insertAll(listOf(
            message("whitespace", 1).copy(content = whitespace),
            message("attachment-only", 2).copy(content = "", attachmentsJson = "[{\"fileName\":\"photo.png\"}]"),
            message("empty", 3).copy(content = "")
        ))

        assertEquals(listOf(
            UserMessageAnchor("whitespace", 1, whitespace, false, false),
            UserMessageAnchor("attachment-only", 2, "", false, false),
            UserMessageAnchor("empty", 3, "", false, false)
        ), dao.getUserMessageAnchors("session").first())
    }

    @Test
    fun compactedUsersRemainWhileInternalSummariesMarkersAndContinuationsAreExcluded() = runBlocking {
        dao.insertAll(listOf(
            message("old-compacted", 1).copy(isCompacted = true),
            message("ordinary", 2),
            message("excluded-from-context", 3).copy(isContextExcluded = true),
            message("resume_ordinary-user-id", 4),
            message("user-summary", 5).copy(isContextSummary = true),
            message("user-marker", 6).copy(content = CONTEXT_COMPACTION_MARKER, isCompactionMarker = true),
            message("resume_internal", 7).copy(continuationOfMessageId = "ordinary"),
            message("continuation-without-resume-prefix", 8).copy(continuationOfMessageId = "ordinary"),
            message("assistant", 9).copy(role = "ASSISTANT"),
            message("tool", 10).copy(role = "TOOL"),
            message("foreign", 11, "other")
        ))

        assertEquals(listOf("old-compacted", "ordinary", "excluded-from-context", "resume_ordinary-user-id"),
            dao.getUserMessageAnchors("session").first().map { it.id })
        assertTrue(dao.getMessageById("old-compacted")!!.isCompacted)
    }

    @Test
    fun notificationPrefixSetsClassificationWithoutRemovingNotificationOrMixedUserRows() = runBlocking {
        val bodies = listOf(
            "notice" to (BACKGROUND_NOTIFICATION_PREFIX + "\nFinished"),
            "prefix-only" to BACKGROUND_NOTIFICATION_PREFIX,
            "mixed-user-input" to (BACKGROUND_NOTIFICATION_PREFIX + "\nUser follow-up"),
            "middle" to ("User quoted " + BACKGROUND_NOTIFICATION_PREFIX),
            "leading-space" to (" " + BACKGROUND_NOTIFICATION_PREFIX),
            "ordinary" to "User input"
        )
        dao.insertAll(bodies.mapIndexed { index, (id, body) ->
            message(id, index.toLong()).copy(content = body)
        })

        val anchors = dao.getUserMessageAnchors("session").first()

        assertEquals(bodies.map { it.first }, anchors.map { it.id })
        assertEquals(bodies.map { it.second }, anchors.map { it.preview })
        assertEquals(listOf(true, true, true, false, false, false), anchors.map { it.isBackgroundNotification })
    }

    @Test
    fun notificationPrefixSessionAndMessageIdsAreBoundAsLiteralValues() = runBlocking {
        val sessionId = "session' OR 1=1 --"
        val messageId = "input' OR 1=1 --"
        val prefix = "['notice_%😀]"
        sessions.upsert(session(sessionId, 9))
        dao.insertAll(listOf(
            message(messageId, 10, sessionId).copy(content = prefix + "literal prefix"),
            message("similar-prefix", 11, sessionId).copy(content = "['noticeXX😀]not a match"),
            message("foreign", 12).copy(content = prefix + "foreign row")
        ))

        val anchors = dao.getUserMessageAnchors(sessionId, prefix).first()

        assertEquals(listOf(messageId, "similar-prefix"), anchors.map { it.id })
        assertEquals(listOf(true, false), anchors.map { it.isBackgroundNotification })
        assertTrue(dao.getUserMessageAnchors(sessionId).first().none { it.isBackgroundNotification })
        assertEquals(MessageLocation(messageId, 10, 9), dao.getMessageLocation(sessionId, messageId))
        assertNull(dao.getMessageLocation("session", messageId))
        assertNull(dao.getMessageLocation(sessionId, "' OR 1=1 --"))
    }

    @Test
    fun locationsRequireMatchingExistingSessionAndReturnItsCurrentGeneration() = runBlocking {
        dao.insertAll(listOf(message("target", 50), message("foreign", 60, "other")))

        assertEquals(MessageLocation("target", 50, 3), dao.getMessageLocation("session", "target"))
        assertEquals(MessageLocation("foreign", 60, 7), dao.getMessageLocation("other", "foreign"))
        assertNull(dao.getMessageLocation("session", "foreign"))
        assertNull(dao.getMessageLocation("other", "target"))
        assertNull(dao.getMessageLocation("session", "missing"))
        assertNull(dao.getMessageLocation("missing", "target"))

        sessions.upsert(sessions.getById("session")!!.copy(executionGeneration = 4))
        assertEquals(MessageLocation("target", 50, 4), dao.getMessageLocation("session", "target"))

        sessions.delete("session")
        assertTrue(dao.hasMessages("session"))
        assertNull(dao.getMessageLocation("session", "target"))
        assertEquals(MessageLocation("foreign", 60, 7), dao.getMessageLocation("other", "foreign"))
    }

    @Test
    fun continuousAnchorFlowReflectsInsertEditsAndSingleAndSessionDeletion() = runBlocking {
        withAnchorCollector { emissions ->
            emissions.awaitAnchors()
            dao.insertAll(listOf(message("first", 1), message("second", 2)))
            emissions.awaitAnchors("first", "second")

            val changed = BACKGROUND_NOTIFICATION_PREFIX + "x".repeat(140)
            dao.updateMessageContent("first", changed)
            val updated = emissions.awaitAnchors("first", "second")
            assertEquals(changed.take(128), updated.first().preview)
            assertTrue(updated.first().hasMorePreview)
            assertTrue(updated.first().isBackgroundNotification)

            dao.deleteMessageById("first")
            val retained = emissions.awaitAnchors("second")
            assertEquals(UserMessageAnchor("second", 2, "Original", false, false), retained.single())
            assertNull(dao.getMessageLocation("session", "first"))

            dao.deleteBySession("session")
            emissions.awaitAnchors()
        }
    }

    @Test
    fun continuousAnchorFlowDropsRewoundRowsAndRetainsRestoredCompactedUsers() = runBlocking {
        dao.insertAll(listOf(
            message("source", 1), message("retained", 3), message("at-cutoff", 10),
            message("future", 20), message("foreign", 30, "other")
        ))
        dao.commitCompaction("session", listOf("source"), listOf(
            message("summary-marker", 10).copy(content = CONTEXT_COMPACTION_MARKER, isCompactionMarker = true),
            message("summary", 11).copy(role = "ASSISTANT", content = "Summary", isContextSummary = true)
        ), "summary")
        assertTrue(dao.getMessageById("source")!!.isCompacted)

        withAnchorCollector { emissions ->
            emissions.awaitAnchors("source", "retained", "at-cutoff", "future")

            dao.rewindConversation("session", 10)

            val remaining = emissions.awaitAnchors("source", "retained")
            assertEquals(listOf("Original", "Original"), remaining.map { it.preview })
            assertFalse(dao.getMessageById("source")!!.isCompacted)
            assertNull(dao.getMessageLocation("session", "at-cutoff"))
            assertNull(dao.getMessageLocation("session", "future"))
            assertEquals(listOf("foreign"), dao.getUserMessageAnchors("other").first().map { it.id })
        }
    }

    private suspend fun withAnchorCollector(
        block: suspend (ReceiveChannel<List<UserMessageAnchor>>) -> Unit
    ) = coroutineScope {
        val emissions = Channel<List<UserMessageAnchor>>(Channel.UNLIMITED)
        val collector = launch {
            dao.getUserMessageAnchors("session").distinctUntilChanged().collect { emissions.send(it) }
        }
        try {
            block(emissions)
        } finally {
            withContext(NonCancellable) {
                collector.cancelAndJoin()
                emissions.cancel()
            }
        }
    }

    private suspend fun ReceiveChannel<List<UserMessageAnchor>>.awaitAnchors(
        vararg messageIds: String
    ): List<UserMessageAnchor> {
        val anchors = withTimeout(10_000) { receive() }
        assertEquals("Anchor order from the existing collector", messageIds.toList(), anchors.map { it.id })
        return anchors
    }

    private fun message(id: String, timestamp: Long, sessionId: String = "session") =
        AgentMessageEntity(id, sessionId, "USER", "Original", timestamp)

    private fun session(id: String, generation: Long) =
        ChatSessionEntity(id, "Session", 1, 1, executionGeneration = generation)
}
