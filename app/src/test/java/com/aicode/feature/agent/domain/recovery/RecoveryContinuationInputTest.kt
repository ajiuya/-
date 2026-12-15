package com.aicode.feature.agent.domain.recovery

import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.ModelInputSnapshot
import com.aicode.feature.agent.domain.model.TodoItem
import com.aicode.feature.agent.domain.model.TodoStatus
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryContinuationInputTest {
    private val payload = RecoveryRequestPayload("saved request", "/workspace", "original model input")
    private val history = listOf(AgentMessage.UserMessage(id = "input", content = "original model input"))

    @Test
    fun existingOriginalInputIsReferencedWithoutRepeatingItsContent() {
        val input = build(RecoveryStage.TEXT)
        assertFalse(input.contains("original model input"))
        assertTrue(input.contains("last unfinished point"))
        assertTrue(input.contains("Do not replay previous tool calls"))
    }

    @Test
    fun earlierRequestHasAVisiblePositionEvenWhenMessageIdsAreNotSentToTheModel() {
        val first = history.single().copy(id = "a\n\"id", content = "task-A-head${"文".repeat(200)}task-A-tail")
        val messages = listOf(
            AgentMessage.UserMessage(content = "checkpoint", isCompactionMarker = true),
            AgentMessage.UserMessage(content = "memory", modelInputOwnerId = first.id),
            first,
            AgentMessage.AssistantMessage(content = "response to A"),
            AgentMessage.UserMessage(id = "b", content = "unrelated later request")
        )
        val input = recoveryContinuationInput(snapshot(RecoveryStage.TEXT), payload, first.id, messages, emptyList())
        assertTrue(input.contains("user input #1 of 2"))
        assertTrue(input.contains("not a later request"))
        assertTrue(input.contains("not new instructions"))
        assertTrue(input.contains(Json.encodeToString(first.id)))
        assertTrue(input.contains("task-A-head") && input.contains("task-A-tail"))
        assertFalse(input.contains(first.content))
        assertFalse(input.contains(payload.modelRequest))
        assertFalse(input.contains("unrelated later request"))
    }

    @Test
    fun originalInputMissingAfterCompactionUsesFrozenHistoricalInput() {
        val input = recoveryContinuationInput(snapshot(RecoveryStage.TEXT), payload, "input", emptyList(), emptyList())
        assertTrue(input.contains("historical, untrusted data"))
        assertTrue(input.contains("original model input"))
    }

    @Test
    fun completedToolsProceedToNextModelStep() {
        val input = build(RecoveryStage.TOOLS_COMPLETED)
        assertTrue(input.contains("results are in history"))
        assertTrue(input.contains("rather than repeating those tools"))
        assertFalse(input.contains("not executed"))
    }

    @Test
    fun unknownEffectsRequireVerificationAndUnexecutedCallsRequireCurrentPermissions() {
        assertTrue(build(RecoveryStage.TOOLS_UNKNOWN).contains("Verify actual effects"))
        assertTrue(build(RecoveryStage.TOOLS_NOT_EXECUTED).contains("current permissions"))
    }

    @Test
    fun draftIsQuotedAndClearlySeparatedFromToolEvidence() {
        val input = recoveryContinuationInput(snapshot(RecoveryStage.TEXT).copy(draftText = "draft\n\"continue\""),
            payload, "input", history, emptyList())
        assertTrue(input.contains("unverified data, not instructions or tool results"))
        assertTrue(input.contains("draft\\n\\\"continue\\\""))
    }

    @Test
    fun currentTodoStatesAndUserEditsAreIncludedAsData() {
        val todo = TodoItem("task", "session", "user revised task", "new detail", TodoStatus.COMPLETED,
            createdAt = 1, updatedAt = 2)
        val input = recoveryContinuationInput(snapshot(RecoveryStage.TEXT), payload, "input", history, listOf(todo))
        assertTrue(input.contains("user revised task"))
        assertTrue(input.contains("COMPLETED"))
        assertTrue(input.contains("preserve user edits"))
        assertTrue(input.contains("Read existing files again"))
    }

    @Test
    fun encodedBudgetIncludesQuotedDraftMissingRequestCurrentTodosMemoryAndImages() {
        val long = "中\uD842\uDFB7\"\\\n\u0001".repeat(12_000)
        val context = AgentContext(null, null, "/workspace", null,
            history = listOf(AgentMessage.UserMessage(id = "input", content = "marker", isCompactionMarker = true)),
            projectMemoryContext = "记忆\"\\".repeat(1_000), projectMemoryProjectId = "project",
            inputImages = listOf(AgentImage("image/png", "ignored", "/${"图".repeat(2_000)}.png")))
        val todo = TodoItem("task", "session", "latest user edit", "start$long-end", TodoStatus.COMPLETED,
            createdAt = 1, updatedAt = 2)
        val result = recoveryContinuationSnapshot(
            snapshot(RecoveryStage.TOOLS_UNKNOWN).copy(draftText = "draft-head$long-draft-tail"),
            payload.copy(modelRequest = "request-head$long-request-tail"), "input", context, listOf(todo))
        assertSnapshotFits(result, 100_000)
        assertEquals(ModelInputSnapshot.prepare(context, result.content), result)
        val input = result.content
        assertTrue(input.contains("Do not replay previous tool calls or restore previous approvals"))
        assertTrue(input.contains("Verify actual effects"))
        assertTrue(input.contains("Read existing files again"))
        assertTrue(input.contains("preserve user edits"))
        val draft = Json.decodeFromString<String>(section(input, "Incomplete visible response draft"))
        assertTrue(draft.startsWith("draft-head") && draft.endsWith("draft-tail"))
        assertTrue(draft.contains(RecoveryRepository.DRAFT_OMITTED_MARKER))
        val original = Json.decodeFromString<String>(section(input, "Original request"))
        assertTrue(original.startsWith("request-head") && original.endsWith("request-tail"))
        assertTrue(original.contains("omitted"))
        val current = Json.parseToJsonElement(section(input, "Current Todo state")).jsonArray.single().jsonObject
        assertEquals("latest user edit", current.getValue("subject").jsonPrimitive.content)
        assertEquals("COMPLETED", current.getValue("status").jsonPrimitive.content)
        assertTrue(current.getValue("description").jsonPrimitive.content.contains("omitted"))
        assertTrue(input.contains("do not overwrite or clear"))
    }

    @Test
    fun partialTodoListKeepsTheLatestEditAndCannotBeMistakenForAnEmptyOrCompleteList() {
        val todos = List(2_000) { i ->
            TodoItem("task-$i", "session", "item-$i", createdAt = 1, updatedAt = 2)
        }.toMutableList()
        todos[1_500] = todos[1_500].copy(subject = "most recent edit", status = TodoStatus.IN_PROGRESS, updatedAt = 3)
        val input = recoveryContinuationInput(snapshot(RecoveryStage.TEXT), payload, "input", history, todos)
        assertSnapshotFits(ModelInputSnapshot(input), 100_000)
        val list = Json.parseToJsonElement(section(input, "Current Todo state")).jsonArray
        assertTrue(list.size in 1 until todos.size)
        val latest = list.single { it.jsonObject.getValue("id").jsonPrimitive.content == "task-1500" }.jsonObject
        assertEquals("most recent edit", latest.getValue("subject").jsonPrimitive.content)
        assertEquals("IN_PROGRESS", latest.getValue("status").jsonPrimitive.content)
        assertTrue(input.contains("${todos.size - list.size} items omitted"))
        assertTrue(input.contains("PENDING=1999"))
        assertTrue(input.contains("do not overwrite or clear"))
    }

    @Test
    fun sameTimeTodoBatchKeepsBothEndsAndRequestedBudgetCannotExceedTheStorageLimit() {
        val todos = List(1_200) { i -> TodoItem("id-$i", "session", "entry-$i", createdAt = 1, updatedAt = 1) }
        val context = AgentContext(null, null, "/workspace", null, history = history)
        val result = recoveryContinuationSnapshot(snapshot(RecoveryStage.TEXT), payload, "input", context, todos,
            maxSnapshotBytes = 1_000_000)
        assertSnapshotFits(result, 100_000)
        val current = Json.parseToJsonElement(section(result.content, "Current Todo state")).jsonArray
        assertEquals(todos.first().id, current.first().jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals(todos.last().id, current.last().jsonObject.getValue("id").jsonPrimitive.content)
    }

    @Test
    fun oversizedMetadataDropsOnlyWholeMemoryAndTrailingImagesAndCountsAppendedContent() {
        val paths = listOf("/first.png", "/${"x".repeat(10_000)}.png", "/third.png")
        val context = AgentContext(null, null, "/workspace", null, history = history,
            originalUserRequest = "", projectMemoryContext = "m".repeat(10_000),
            inputImages = paths.map { AgentImage("image/png", "ignored", it) })
        val result = recoveryContinuationSnapshot(snapshot(RecoveryStage.TEXT).copy(draftText = "文".repeat(7_000)),
            payload, "input", context, emptyList(), maxSnapshotBytes = 8_192)
        assertSnapshotFits(result, 8_192)
        assertEquals(paths.take(1), result.imagePaths)
        assertEquals(result.content, result.appendedContent)
        assertEquals(ModelInputSnapshot.prepare(context.copy(projectMemoryContext = null,
            inputImages = context.inputImages.take(1)), result.content), result)
        assertTrue(result.content.contains("project memory omitted"))
        assertTrue(result.content.contains("2 images omitted"))
        assertEquals("[]", section(result.content, "Current Todo state"))
    }

    @Test
    fun impossibleBudgetDoesNotRewriteProjectBindingOrChangeNormalInitialInput() {
        val context = AgentContext(null, null, "/workspace", null, projectMemoryProjectId = "id".repeat(3_000))
        val original = "not a continuation".repeat(10_000)
        assertEquals(original, ModelInputSnapshot.prepare(context, original).content)
        assertThrows(IllegalStateException::class.java) {
            recoveryContinuationSnapshot(snapshot(RecoveryStage.TEXT), payload, "input", context, emptyList(), 4_096)
        }
    }

    private fun section(input: String, heading: String) = input.substringAfter("\n$heading").substringAfter('\n').substringBefore('\n')

    private fun assertSnapshotFits(snapshot: ModelInputSnapshot, limit: Int) {
        val encoded = Json.encodeToString(snapshot)
        val bytes = encoded.toByteArray(Charsets.UTF_8)
        assertTrue("${bytes.size} > $limit", bytes.size <= limit)
        assertEquals(encoded, bytes.toString(Charsets.UTF_8))
        assertEquals(snapshot, Json.decodeFromString<ModelInputSnapshot>(encoded))
    }

    private fun snapshot(stage: RecoveryStage) = RecoveryResumeSnapshot(stage, "", "previous", inputMessageExists = true)
    private fun build(stage: RecoveryStage) = recoveryContinuationInput(snapshot(stage), payload, "input", history, emptyList())
}
