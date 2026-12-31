package com.aicode.feature.agent.domain.tool.history

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aicode.feature.agent.data.local.dao.AUTO_TRUNCATION_ID_PREFIX
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRequestPayload
import com.aicode.feature.agent.domain.recovery.RecoveryStatus
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.presentation.BACKGROUND_NOTIFICATION_PREFIX
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@RunWith(AndroidJUnit4::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class ChatHistoryToolTest {
    private lateinit var db: AgentDatabase
    private lateinit var recovery: RecoveryRepository
    private lateinit var context: AgentContext
    private lateinit var tool: ChatHistoryTool
    private val messages get() = db.agentMessageDao()

    @Before fun setUp() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AgentDatabase::class.java)
            .allowMainThreadQueries().build()
        db.chatSessionDao().upsertAll(listOf(
            ChatSessionEntity("chat", "Main", 1, 1, workspacePath = "/work"),
            ChatSessionEntity("child", "Child", 1, 1, workspacePath = "/work", parentId = "chat")
        ))
        recovery = RecoveryRepository(db)
        val request = recovery.enqueue("chat", RecoveryRequestPayload("Check history", "/work"), "local")
        val run = checkNotNull(recovery.claim(request.id, "local"))
        context = AgentContext(null, null, "/work", null, sessionId = "chat", recoveryRunId = run.id)
        tool = ChatHistoryTool(messages, recovery)
    }

    @After fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    private fun user(id: String, content: String = id) = AgentMessageEntity(id, "chat", "USER", content, 10)

    private suspend fun call(args: String, source: AgentContext = context) =
        tool.executeWithContext(Json.parseToJsonElement(args).jsonObject, source)

    private suspend fun success(args: String): JsonObject {
        val result = call(args)
        assertTrue(result.toString(), result is ToolResult.Success)
        return (result as ToolResult.Success).data.jsonObject
    }

    private fun JsonObject.ids() = getValue("items").jsonArray.map { it.jsonObject.getValue("message_id").jsonPrimitive.content }

    @Test fun findsOriginalAfterCompactionAndReadsByCodePoint() = runBlocking<Unit> {
        val prefix = "甲".repeat(767) + "𠮷"
        val tail = "保留 100%_CSV 的格式"
        messages.insertAll(listOf(user("original", prefix + tail), user("other", "100XXCSV")))
        messages.commitCompaction("chat", listOf("original"), listOf(
            user("marker").copy(isCompactionMarker = true),
            user("summary", tail).copy(role = "ASSISTANT", isContextSummary = true)
        ), "summary")

        val hits = success("""{"action":"search","query":"100%_csv"}""")
        assertEquals(listOf("original"), hits.ids())
        val hit = hits.getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(true), hit["compacted"])
        assertTrue(hit.getValue("snippet").jsonPrimitive.content.contains(tail))
        val first = success("""{"action":"read","message_id":"original"}""")
        assertEquals(JsonPrimitive(prefix), first["content"])
        assertEquals(JsonPrimitive(768), first["next_body_offset"])
        assertEquals(JsonPrimitive(768 + tail.length), first["body_length"])
        val last = success("""{"action":"read","message_id":"original","body_offset":768,"body_limit":768}""")
        assertEquals(JsonPrimitive(tail), last["content"])
        assertEquals(JsonPrimitive(false), last["has_more"])
        assertFalse("next_body_offset" in last)
    }

    @Test fun hidesSupplementalTruncationInputButKeepsIdenticalUserWords() = runBlocking<Unit> {
        val text = "Your response was truncated. Continue from where it stopped."
        val automatic = user("${AUTO_TRUNCATION_ID_PREFIX}test", text)
        messages.insert(user("real", text))
        assertTrue(recovery.commitSupplementalInput(checkNotNull(context.recoveryRunId), automatic))
        assertEquals(automatic, messages.getMessageById(automatic.id))
        assertEquals(listOf("real"), success("""{"action":"search"}""").ids())
        assertEquals(listOf("real"), success("""{"action":"search","query":"truncated","role":"user"}""").ids())
        assertEquals(JsonPrimitive(text), success("""{"action":"read","message_id":"real"}""")["content"])
        assertEquals("MESSAGE_NOT_FOUND", (call("""{"action":"read","message_id":"${automatic.id}"}""") as ToolResult.Error).code)
        assertEquals("INVALID_ARGUMENT", (call("""{"action":"search","cursor":"${automatic.id}"}""") as ToolResult.Error).code)
    }

    @Test fun readsAndSearchesThroughEmbeddedNul() = runBlocking<Unit> {
        val text = "甲\u0000乙"
        messages.insert(user("nul", text))
        val hit = success("""{"action":"search","query":"乙"}""").getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(text), hit["snippet"])
        assertEquals(JsonPrimitive(3), hit["body_length"])
        val first = success("""{"action":"read","message_id":"nul","body_limit":2}""")
        assertEquals(JsonPrimitive("甲\u0000"), first["content"])
        assertEquals(JsonPrimitive(2), first["next_body_offset"])
        val last = success("""{"action":"read","message_id":"nul","body_offset":2}""")
        assertEquals(JsonPrimitive("乙"), last["content"])
        assertEquals(JsonPrimitive(false), last["has_more"])
        messages.insertAll(listOf(user("without", "甲乙"), user("control", "甲\u0001乙")))
        assertEquals(listOf("nul"), success("""{"action":"search","query":${JsonPrimitive(text)}}""").ids())
        assertEquals(listOf("without"), success("""{"action":"search","query":"甲乙"}""").ids())
    }

    @Test fun boundsNulSlicesByCodePointEvenAfterSupplementaryCharacters() = runBlocking<Unit> {
        val aroundHit = "\u0000\u0001" + "甲".repeat(46) + "𠮷TAG"
        val text = "𠮷".repeat(255) + aroundHit + "乙".repeat(200) + "𠮷"
        messages.insert(user("mixed", text).copy(role = "ASSISTANT"))
        val hit = success("""{"action":"search","query":"𠮷tag"}""").getValue("items").jsonArray.single().jsonObject
        assertEquals(JsonPrimitive(aroundHit + "乙".repeat(140)), hit["snippet"])
        assertEquals(JsonPrimitive(508), hit["body_length"])
        val middle = success("""{"action":"read","message_id":"mixed","body_offset":254,"body_limit":4}""")
        assertEquals(JsonPrimitive("𠮷\u0000\u0001甲"), middle["content"])
        assertEquals(JsonPrimitive(258), middle["next_body_offset"])
        assertTrue(checkNotNull(messages.readChatHistory("chat", "mixed", 254, 4)).utf8.size <= 16)
        val last = success("""{"action":"read","message_id":"mixed","body_offset":507,"body_limit":1}""")
        assertEquals(JsonPrimitive("𠮷"), last["content"])
        assertEquals(JsonPrimitive(false), last["has_more"])
    }

    @Test fun paginatesTiedTimestampsWithoutRepeatingMessages() = runBlocking<Unit> {
        messages.insertAll(listOf(user("first"), user("reply").copy(role = "ASSISTANT"), user("second"), user("third")))
        val first = success("""{"action":"search","role":"user","limit":2}""")
        assertEquals(listOf("third", "second"), first.ids())
        assertEquals(JsonPrimitive("second"), first["next_cursor"])
        messages.insert(user("newer").copy(timestamp = 11))
        val next = success("""{"action":"search","role":"user","limit":2,"cursor":"second"}""")
        assertEquals(listOf("first"), next.ids())
        assertFalse("next_cursor" in next)
        assertEquals(listOf("reply"), success("""{"action":"search","role":"assistant"}""").ids())
        assertEquals(listOf("newer", "third", "second", "reply", "first"), success("""{"action":"search"}""").ids())
        messages.deleteMessageById("second")
        assertEquals("INVALID_ARGUMENT", (call("""{"action":"search","cursor":"second"}""") as ToolResult.Error).code)
    }

    @Test fun searchAndReadShareSessionAndVisibilityRules() = runBlocking<Unit> {
        val hidden = listOf(
            user("foreign").copy(sessionId = "child"), user("tool").copy(role = "TOOL"),
            user("summary").copy(role = "ASSISTANT", isContextSummary = true),
            user("marker").copy(isCompactionMarker = true), user("excluded").copy(isContextExcluded = true),
            user("continuation").copy(continuationOfMessageId = "old"),
            user("notice", "$BACKGROUND_NOTIFICATION_PREFIX\nnotice"), user("empty", "")
        )
        messages.insertAll(hidden + user("visible", "public text").copy(role = "ASSISTANT", reasoning = "hidden thoughts",
            thinkingBlocksJson = "hidden reasoning", modelInputSnapshotJson = "hidden instructions",
            attachmentsJson = "hidden attachment", toolCallsJson = "hidden tool call", continuationDraft = "hidden draft"))
        val results = success("""{"action":"search"}""")
        assertEquals(listOf("visible"), results.ids())
        assertFalse(results.toString().contains("hidden"))
        assertFalse(success("""{"action":"read","message_id":"visible"}""").toString().contains("hidden"))
        assertTrue(success("""{"action":"search","query":"hidden"}""").ids().isEmpty())
        for (id in hidden.map { it.id } + "missing") {
            assertEquals(id, "MESSAGE_NOT_FOUND", (call("""{"action":"read","message_id":"$id"}""") as ToolResult.Error).code)
        }
        assertEquals("INVALID_ARGUMENT", (call("""{"action":"search","cursor":"foreign"}""") as ToolResult.Error).code)
    }

    @Test fun rejectsMissingMismatchedAndFinishedRuns() = runBlocking<Unit> {
        val args = """{"action":"search"}"""
        for (source in listOf(context.copy(sessionId = null), context.copy(recoveryRunId = null),
            context.copy(sessionId = "child"), context.copy(recoveryRunId = "wrong"))) {
            assertEquals("HISTORY_UNAVAILABLE", (call(args, source) as ToolResult.Error).code)
        }
        assertTrue(recovery.finish(checkNotNull(context.recoveryRunId), RecoveryStatus.COMPLETED))
        assertEquals("HISTORY_UNAVAILABLE", (call(args) as ToolResult.Error).code)
    }

    @Test fun rejectsScopeOverridesWrongTypesAndInvalidRanges() = runBlocking<Unit> {
        messages.insert(user("m"))
        for (args in listOf(
            """{"action":"search","session_id":"child"}""", """{"action":"search","role":"tool"}""",
            """{"action":"search","limit":0}""", """{"action":"search","limit":11}""",
            """{"action":"search","query":"${"x".repeat(129)}"}""", """{"action":"search","query":{}}""",
            """{"action":"read"}""", """{"action":"read","message_id":"m","query":"m"}""",
            """{"action":"read","message_id":"m","body_limit":"1"}""", """{"action":"read","message_id":"m","body_limit":4097}""",
            """{"action":"read","message_id":"m","body_offset":-1}""", """{"action":"read","message_id":"m","body_offset":2}"""
        )) assertEquals(args, "INVALID_ARGUMENT", (call(args) as ToolResult.Error).code)
    }
}
