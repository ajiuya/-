package com.aicode.feature.agent.domain.provider

import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.tool.ToolCall
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.Gson
import com.aicode.feature.agent.domain.model.ReasoningEffort
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.Reader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject as KxJsonObject
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

class GeminiAdapterTest {

    /** 捕获上送的请求体，并返回可配置的响应 JSON。 */
    private class FakeApi(var responseJson: String) : GeminiApi {
        var lastRequest: Map<*, *>? = null
        var lastUrl: String? = null

        override suspend fun generateContent(
            url: String,
            apiKey: String,
            extraHeaders: Map<String, String>,
            request: Any
        ): JsonObject {
            lastUrl = url
            lastRequest = request as Map<*, *>
            return JsonParser.parseString(responseJson).asJsonObject
        }

        override fun streamGenerateContent(
            url: String,
            apiKey: String,
            extraHeaders: Map<String, String>,
            request: Any
        ): Call<ResponseBody> = throw UnsupportedOperationException("本测试只覆盖非流式路径")

        override suspend fun createInteraction(
            url: String,
            apiKey: String,
            extraHeaders: Map<String, String>,
            request: Any
        ): JsonObject {
            lastUrl = url
            lastRequest = request as Map<*, *>
            return JsonParser.parseString(responseJson).asJsonObject
        }

        override fun streamInteraction(
            url: String,
            apiKey: String,
            extraHeaders: Map<String, String>,
            request: Any
        ): Call<ResponseBody> = throw UnsupportedOperationException("本测试只覆盖非流式路径")
    }

    private fun textResponse(
        finishReason: String = "STOP",
        candidateTokens: Int = 5,
        thoughtTokens: Int = 0
    ) = """
        {
          "candidates": [{
            "finishReason": "$finishReason",
            "content": {"role": "model", "parts": [{"text": "ok"}]}
          }],
          "usageMetadata": {
            "promptTokenCount": 10,
            "candidatesTokenCount": $candidateTokens,
            "thoughtsTokenCount": $thoughtTokens
          }
        }
    """.trimIndent()

    private fun adapter(api: FakeApi, maxOutput: Int? = null): GeminiAdapter =
        GeminiAdapter(api).apply {
            apiKey = "k"
            maxOutputTokens = maxOutput
        }

    private fun user(text: String) = AgentMessage.UserMessage(content = text)

    @Suppress("UNCHECKED_CAST")
    private fun contents(request: Map<*, *>?): List<Map<*, *>> =
        request?.get("contents") as? List<Map<*, *>> ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    private fun generationConfig(request: Map<*, *>?): Map<*, *> =
        request?.get("generationConfig") as? Map<*, *> ?: emptyMap<Any, Any>()

    @Test
    fun max_output_tokens_and_thinking_config_coexist_in_generation_config() = runTest {
        val api = FakeApi(textResponse())
        // 两者曾各自覆盖式写 generationConfig，只会剩下后写的那个。
        adapter(api, maxOutput = 64000)
            .apply { model = "gemini-3-flash-preview" }
            .complete("sys", listOf(user("hi")), reasoningEffort = "high")

        val config = generationConfig(api.lastRequest)
        assertEquals(64000, config["maxOutputTokens"])
        assertEquals(mapOf("thinkingLevel" to "high", "includeThoughts" to true), config["thinkingConfig"])
    }

    @Test
    fun budgetZero_omits_includeThoughts() = runTest {
        val api = FakeApi(textResponse())
        // Gemini 拒绝 thinkingBudget=0 与 includeThoughts=true 同发（invalid argument），
        // 关闭思考的 2.5 系模型必须只发预算。
        adapter(api)
            .apply { model = "gemini-2.5-flash" }
            .complete("sys", listOf(user("hi")), reasoningEffort = "none")

        val config = generationConfig(api.lastRequest)
        assertEquals(mapOf("thinkingBudget" to 0), config["thinkingConfig"])
    }

    @Test
    fun max_output_tokens_absent_when_metadata_missing() = runTest {
        val api = FakeApi(textResponse())
        adapter(api, maxOutput = null).complete("sys", listOf(user("hi")))

        assertFalse(generationConfig(api.lastRequest).containsKey("maxOutputTokens"))
    }

    @Test
    fun output_tokens_include_thought_tokens() = runTest {
        val api = FakeApi(textResponse(candidateTokens = 20, thoughtTokens = 30))
        val result = adapter(api).complete("sys", listOf(user("hi")))

        // 思考按输出价计费，只取 candidatesTokenCount 会少算。
        assertEquals(50, result.outputTokens)
        assertEquals(10, result.inputTokens)
    }

    @Test
    fun max_tokens_finish_reason_marks_response_truncated() = runTest {
        val api = FakeApi(textResponse(finishReason = "MAX_TOKENS"))
        val result = adapter(api).complete("sys", listOf(user("hi")))

        assertTrue(result.isTruncated)
        assertFalse(result.isAborted)
    }

    @Test
    fun safety_finish_reason_marks_response_aborted() = runTest {
        val api = FakeApi(textResponse(finishReason = "SAFETY"))
        val result = adapter(api).complete("sys", listOf(user("hi")))

        assertTrue(result.isAborted)
    }

    @Test
    fun function_call_id_is_used_as_tool_call_id() = runTest {
        val api = FakeApi(
            """
            {
              "candidates": [{
                "finishReason": "STOP",
                "content": {"role": "model", "parts": [
                  {"functionCall": {"id": "call-1", "name": "readFile", "args": {"path": "a.txt"}}},
                  {"functionCall": {"id": "call-2", "name": "readFile", "args": {"path": "b.txt"}}}
                ]}
              }]
            }
            """.trimIndent()
        )
        val result = adapter(api).complete("sys", listOf(user("hi")))

        // 都用函数名当 id 时，同名工具的并行调用会互相覆盖结果。
        assertEquals(listOf("call-1", "call-2"), result.toolCalls.map { it.id })
        assertEquals(listOf("readFile", "readFile"), result.toolCalls.map { it.name })
    }

    private suspend fun repeatedReads(): AgentMessage.AssistantMessage {
        val api = FakeApi(
            """{"candidates":[{"finishReason":"STOP","content":{"parts":[
                {"functionCall":{"name":"readFile","args":{"path":"a"}},"thoughtSignature":"sig-a"},
                {"functionCall":{"name":"readFile","args":{"path":"b"}}}
            ]}}]}"""
        )
        val response = adapter(api).complete("sys", listOf(user("hi")))
        return AgentMessage.AssistantMessage(
            content = response.content,
            toolCalls = response.toolCalls,
            thinkingBlocksJson = requireNotNull(response.thinkingBlocksJson)
        )
    }

    private suspend fun replay(
        assistant: AgentMessage.AssistantMessage,
        vararg results: AgentMessage.ToolResultMessage
    ): List<JsonArray> {
        val api = FakeApi(textResponse())
        adapter(api).complete("sys", listOf(user("hi"), assistant, *results))
        return contents(api.lastRequest).drop(1).map { Gson().toJsonTree(it["parts"]).asJsonArray }
    }

    @Test
    fun missing_function_call_ids_are_local_and_unique_within_and_across_requests() = runTest {
        val first = repeatedReads()
        val ids = (first.toolCalls + repeatedReads().toolCalls).map { it.id }
        assertEquals(4, ids.distinct().size)
        assertTrue(ids.all { it.isNotBlank() && it != "readFile" })
        assertFalse(JsonParser.parseString(first.thinkingBlocksJson).asJsonArray.any {
            it.asJsonObject.getAsJsonObject("functionCall").has("id")
        })
    }

    @Test
    fun native_stream_pairs_each_preview_with_its_final_call_even_without_ids() = runTest {
        val api = mockk<GeminiApi>()
        val first = """{"functionCall":{"name":"readFile","args":{"path":"a"}},"thoughtSignature":"sig"}"""
        val second = """{"functionCall":{"id":" ","name":"readFile","args":{"path":"a"}}}"""
        val third = """{"functionCall":{"id":"native-3","name":"readFile","args":{}}}"""
        val data = """
            data: {"candidates":[{"content":{"parts":[$first]}}]}
            data: {"candidates":[{"finishReason":"STOP","content":{"parts":[$second,$third]}}]}
        """.trimIndent()
        every { api.streamGenerateContent(any(), any(), any(), any()) } answers { call(data.toResponseBody()) }
        val provider = GeminiAdapter(api).apply {
            firstByteTimeoutMs = 0
            maxNetworkRetries = 0
        }
        val localIds = mutableSetOf<String>()
        repeat(2) {
            val chunks = provider.completeStream("sys", listOf(user("hi"))).toList()
            val previews = chunks.filterIsInstance<AIStreamChunk.ToolCallArgumentsDelta>()
            val response = chunks.filterIsInstance<AIStreamChunk.Final>().single().response
            val ids = response.toolCalls.map { it.id }
            assertEquals(3, ids.size)
            assertEquals("native-3", ids.last())
            assertEquals(ids, previews.map { it.id })
            assertEquals(response.toolCalls.map { KxJsonObject(it.arguments).toString() }, previews.map { it.accumulated })
            assertEquals(JsonParser.parseString("[$first,$second,$third]"), JsonParser.parseString(response.thinkingBlocksJson!!))
            localIds.addAll(ids.take(2))
        }
        assertEquals(4, localIds.size)
        assertTrue(localIds.all { it.isNotBlank() && it != "readFile" })
    }

    @Test
    fun local_ids_never_go_on_wire_and_results_follow_declaration_order() = runTest {
        val assistant = repeatedReads()
        val (a, b) = assistant.toolCalls
        for (snapshot in listOf(assistant.thinkingBlocksJson, "")) {
            val (model, results) = replay(
                assistant.copy(thinkingBlocksJson = snapshot),
                AgentMessage.ToolResultMessage(b.id, b.name, "second"),
                AgentMessage.ToolResultMessage(a.id, a.name, "first")
            )
            if (snapshot.isNotEmpty()) assertEquals(JsonParser.parseString(snapshot), model)
            val calls = model.map { it.asJsonObject.getAsJsonObject("functionCall") }
            val replies = results.map { it.asJsonObject.getAsJsonObject("functionResponse") }
            assertTrue((calls + replies).all { !it.has("id") && it["name"].asString == "readFile" })
            assertEquals(listOf("a", "b"), calls.map { it.getAsJsonObject("args")["path"].asString })
            assertEquals(listOf("first", "second"), replies.map { it.getAsJsonObject("response")["result"].asString })
        }
    }

    @Test
    fun trimmed_or_unanswered_calls_are_not_revived_from_a_signed_snapshot() = runTest {
        val assistant = repeatedReads()
        val kept = assistant.toolCalls.last()
        val result = AgentMessage.ToolResultMessage(kept.id, kept.name, "second")
        for (calls in listOf(assistant.toolCalls, listOf(kept))) {
            val (model, replies) = replay(assistant.copy(toolCalls = calls), result)
            val call = model.single().asJsonObject.getAsJsonObject("functionCall")
            assertEquals("b", call.getAsJsonObject("args")["path"].asString)
            assertFalse(call.has("id"))
            assertFalse(replies.single().asJsonObject.getAsJsonObject("functionResponse").has("id"))
        }
        assertTrue(replay(assistant.copy(toolCalls = emptyList()), result).isEmpty())
    }

    @Test
    fun a_snapshot_in_a_different_order_cannot_swap_same_named_calls() = runTest {
        val assistant = repeatedReads()
        val (a, b) = assistant.toolCalls
        val (model, replies) = replay(
            assistant.copy(toolCalls = listOf(b, a)),
            AgentMessage.ToolResultMessage(a.id, a.name, "first"),
            AgentMessage.ToolResultMessage(b.id, b.name, "second")
        )
        assertEquals(listOf("b", "a"), model.map {
            it.asJsonObject.getAsJsonObject("functionCall").getAsJsonObject("args")["path"].asString
        })
        assertEquals(listOf("second", "first"), replies.map {
            it.asJsonObject.getAsJsonObject("functionResponse").getAsJsonObject("response")["result"].asString
        })
    }

    @Test
    fun explicit_native_ids_take_precedence_over_legacy_and_local_id_patterns() = runTest {
        for (id in listOf("readFile", repeatedReads().toolCalls.first().id)) {
            val snapshot = """[{"functionCall":{"id":"$id","name":"readFile","args":{}},"thoughtSignature":"sig"}]"""
            val call = ToolCall(id, "readFile", emptyMap())
            val (model, replies) = replay(
                AgentMessage.AssistantMessage(content = "", toolCalls = listOf(call), thinkingBlocksJson = snapshot),
                AgentMessage.ToolResultMessage(call.id, call.name, "ok")
            )
            assertEquals(JsonParser.parseString(snapshot), model)
            assertEquals(call.id, replies.single().asJsonObject.getAsJsonObject("functionResponse")["id"].asString)
        }
    }

    @Test
    fun text_history_keeps_a_native_signature_but_not_interaction_steps() = runTest {
        val signed = """[{"text":"ok","thoughtSignature":"sig"}]"""
        val message = AgentMessage.AssistantMessage(content = "ok", thinkingBlocksJson = signed)
        assertEquals(JsonParser.parseString(signed), replay(message).single())
        val stale = """[{"type":"function_call","id":"c1","name":"readFile","arguments":{}}]"""
        val rebuilt = replay(message.copy(thinkingBlocksJson = stale)).single()
        assertEquals(JsonParser.parseString("""[{"text":"ok"}]"""), rebuilt)
    }

    @Test
    fun parts_with_signature_are_snapshotted_and_plain_text_is_not() = runTest {
        val withSignature = FakeApi(
            """
            {
              "candidates": [{
                "finishReason": "STOP",
                "content": {"role": "model", "parts": [
                  {"text": "答案", "thoughtSignature": "sig-a"}
                ]}
              }]
            }
            """.trimIndent()
        )
        val signed = adapter(withSignature).complete("sys", listOf(user("hi")))
        assertTrue(signed.thinkingBlocksJson!!.contains("sig-a"))

        val plain = FakeApi(textResponse())
        val unsigned = adapter(plain).complete("sys", listOf(user("hi")))
        // 纯文本轮不需要原样回传，存快照只会让历史正文双写。
        assertNull(unsigned.thinkingBlocksJson)
    }

    @Test
    fun assistant_history_replays_parts_snapshot_verbatim() = runTest {
        val api = FakeApi(textResponse())
        val snapshot = """[{"text":"上轮答案","thoughtSignature":"sig-a"},""" +
            """{"functionCall":{"id":"call-1","name":"readFile","args":{"path":"a.txt"}}}]"""
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "上轮答案",
                    toolCalls = listOf(ToolCall(id = "call-1", name = "readFile", arguments = KxJsonObject(emptyMap()))),
                    thinkingBlocksJson = snapshot
                ),
                AgentMessage.ToolResultMessage(id = "call-1", toolName = "readFile", result = "body")
            )
        )

        val model = contents(api.lastRequest).first { it["role"] == "model" }
        val parts = model["parts"] as com.google.gson.JsonArray
        assertEquals("sig-a", parts[0].asJsonObject.get("thoughtSignature").asString)
        assertEquals("call-1", parts[1].asJsonObject.getAsJsonObject("functionCall").get("id").asString)
    }

    @Test
    fun assistantImagesAreRebuiltAlongsideTextAndToolCallsWithoutNativeSnapshots() = runTest {
        val api = FakeApi(textResponse())
        val image = AgentImage("image/png", "aW1hZ2U=")
        val call = ToolCall("call-image", "readFile", emptyMap())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(content = "Generated image", images = listOf(image), toolCalls = listOf(call)),
                AgentMessage.ToolResultMessage(id = call.id, toolName = call.name, result = "body")
            )
        )

        val sent = JsonParser.parseString(com.google.gson.Gson().toJson(api.lastRequest)).asJsonObject
        val model = sent.getAsJsonArray("contents")[1].asJsonObject
        assertEquals("model", model.get("role").asString)
        val parts = model.getAsJsonArray("parts")
        assertEquals(3, parts.size())
        assertEquals("Generated image", parts[0].asJsonObject.get("text").asString)
        val inline = parts[1].asJsonObject.getAsJsonObject("inline_data")
        assertEquals(image.mimeType, inline.get("mime_type").asString)
        assertEquals(image.base64Data, inline.get("data").asString)
        assertEquals(call.name, parts[2].asJsonObject.getAsJsonObject("functionCall").get("name").asString)
        assertEquals(call.id, parts[2].asJsonObject.getAsJsonObject("functionCall").get("id").asString)
        assertFalse(model.toString().contains("thoughtSignature"))
        val result = sent.getAsJsonArray("contents")[2].asJsonObject.getAsJsonArray("parts")[0].asJsonObject
        assertEquals(call.id, result.getAsJsonObject("functionResponse").get("id").asString)
    }

    @Test
    fun imageOnlyAssistantHistoryIsNotDroppedWithoutNativeSnapshots() = runTest {
        val api = FakeApi(textResponse())
        val image = AgentImage("image/png", "aW1hZ2U=")
        adapter(api).complete("sys", listOf(user("hi"),
            AgentMessage.AssistantMessage(content = "", images = listOf(image))))

        val sent = JsonParser.parseString(com.google.gson.Gson().toJson(api.lastRequest)).asJsonObject
        val model = sent.getAsJsonArray("contents")[1].asJsonObject
        assertEquals("model", model.get("role").asString)
        val parts = model.getAsJsonArray("parts")
        assertEquals(1, parts.size())
        assertEquals(image.base64Data, parts[0].asJsonObject.getAsJsonObject("inline_data").get("data").asString)
    }

    @Test
    fun assistant_history_rebuilds_parts_without_snapshot() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(content = "上轮答案")
            )
        )

        val model = contents(api.lastRequest).first { it["role"] == "model" }
        @Suppress("UNCHECKED_CAST")
        val parts = model["parts"] as List<Map<*, *>>
        assertEquals("上轮答案", parts.single()["text"])
    }

    @Test
    fun function_response_carries_name_and_call_id() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "call-1", name = "readFile", arguments = KxJsonObject(emptyMap())))
                ),
                AgentMessage.ToolResultMessage(id = "call-1", toolName = "readFile", result = "body")
            )
        )

        val toolTurn = contents(api.lastRequest).last()
        @Suppress("UNCHECKED_CAST")
        val parts = toolTurn["parts"] as List<Map<*, *>>
        val functionResponse = parts.single()["functionResponse"] as Map<*, *>
        assertEquals("readFile", functionResponse["name"])
        assertEquals("call-1", functionResponse["id"])
    }

    @Test
    fun legacy_function_response_omits_id_when_it_equals_name() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "readFile", name = "readFile", arguments = KxJsonObject(emptyMap())))
                ),
                // 旧数据里 tool 结果的 id 就是函数名，此时不该再发 id。
                AgentMessage.ToolResultMessage(id = "readFile", toolName = "readFile", result = "body")
            )
        )

        val toolTurn = contents(api.lastRequest).last()
        @Suppress("UNCHECKED_CAST")
        val parts = toolTurn["parts"] as List<Map<*, *>>
        val functionResponse = parts.single()["functionResponse"] as Map<*, *>
        assertFalse(functionResponse.containsKey("id"))
    }

    @Test
    fun parallel_tool_results_share_one_user_turn() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(
                        ToolCall(id = "call-1", name = "readFile", arguments = KxJsonObject(emptyMap())),
                        ToolCall(id = "call-2", name = "readFile", arguments = KxJsonObject(emptyMap()))
                    )
                ),
                AgentMessage.ToolResultMessage(id = "call-1", toolName = "readFile", result = "a"),
                AgentMessage.ToolResultMessage(id = "call-2", toolName = "readFile", result = "b")
            )
        )

        // 两个 functionResponse 拆成两轮会被网关判成 tool 结果缺失（HTTP 400）。
        val toolTurns = contents(api.lastRequest).filter { it["role"] == "user" }.drop(1)
        assertEquals(1, toolTurns.size)
        @Suppress("UNCHECKED_CAST")
        val parts = toolTurns.single()["parts"] as List<Map<*, *>>
        assertEquals(
            listOf("call-1", "call-2"),
            parts.map { (it["functionResponse"] as Map<*, *>)["id"] }
        )
    }

    @Test
    fun user_text_after_tool_results_starts_new_turn() = runTest {
        val api = FakeApi(textResponse())
        adapter(api).complete(
            "sys",
            listOf(
                user("hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "call-1", name = "readFile", arguments = KxJsonObject(emptyMap())))
                ),
                AgentMessage.ToolResultMessage(id = "call-1", toolName = "readFile", result = "a"),
                user("继续"),
                AgentMessage.AssistantMessage(
                    content = "",
                    toolCalls = listOf(ToolCall(id = "call-2", name = "readFile", arguments = KxJsonObject(emptyMap())))
                ),
                AgentMessage.ToolResultMessage(id = "call-2", toolName = "readFile", result = "b")
            )
        )

        val userTurns = contents(api.lastRequest).filter { it["role"] == "user" }
        assertEquals(4, userTurns.size)
        @Suppress("UNCHECKED_CAST")
        val lastParts = userTurns.last()["parts"] as List<Map<*, *>>
        assertEquals("call-2", (lastParts.single()["functionResponse"] as Map<*, *>)["id"])
    }

    // ── Interactions API（useResponseApi = true）─────────────────────────────

    private fun interactionsAdapter(api: FakeApi, maxOutput: Int? = null): GeminiAdapter =
        adapter(api, maxOutput).apply {
            useResponseApi = true
            baseUrl = "https://generativelanguage.googleapis.com/"
        }

    private fun interactionResponse(status: String = "completed") = """
        {
          "id": "int_1",
          "status": "$status",
          "steps": [{"type": "model_output", "content": [{"type": "text", "text": "ok"}]}],
          "usage": {
            "total_input_tokens": 10,
            "total_output_tokens": 20,
            "total_thought_tokens": 30,
            "total_cached_tokens": 4
          }
        }
    """.trimIndent()

    @Test
    fun interactions_posts_to_the_shared_endpoint_with_model_in_body() = runTest {
        val api = FakeApi(interactionResponse())
        interactionsAdapter(api).complete("sys", listOf(user("hi")))

        // 模型名在请求体里，端点不再带 `models/{model}:generateContent`
        assertEquals("https://generativelanguage.googleapis.com/v1beta/interactions", api.lastUrl)
        assertEquals("gemini-1.5-flash", api.lastRequest?.get("model"))
    }

    @Test
    fun interactions_is_stateless_with_string_system_instruction() = runTest {
        val api = FakeApi(interactionResponse())
        interactionsAdapter(api).complete("你是助手", listOf(user("hi")))

        // 本地 messages 才是唯一事实源，服务端状态会与上下文压缩/重新生成冲突
        assertEquals(false, api.lastRequest?.get("store"))
        assertFalse(api.lastRequest!!.containsKey("previous_interaction_id"))
        // system_instruction 是顶层字符串，不再是 {role, parts} 对象
        assertEquals("你是助手", api.lastRequest?.get("system_instruction"))
    }

    @Test
    fun interactions_generation_config_uses_thinking_level_not_budget() = runTest {
        val api = FakeApi(interactionResponse())
        interactionsAdapter(api, maxOutput = 64000)
            .apply { model = "gemini-3-flash-preview" }
            .complete("sys", listOf(user("hi")), reasoningEffort = "max")

        @Suppress("UNCHECKED_CAST")
        val config = api.lastRequest?.get("generation_config") as Map<*, *>
        assertEquals(64000, config["max_output_tokens"])
        // thinkingBudget 在 Interactions 里不存在；该模型最高只到 high，max 向下取最近档
        assertEquals("high", config["thinking_level"])
        assertFalse(config.containsKey("thinkingConfig"))
        // 不显式要摘要就拿不到可展示的思考文本
        assertEquals("auto", config["thinking_summaries"])
        // Interactions 的 GenerationConfig 里没有 temperature 字段
        assertFalse(config.containsKey("temperature"))
    }

    @Test
    fun interactions_omits_thinking_fields_for_non_thinking_models() = runTest {
        val api = FakeApi(interactionResponse())
        // 不思考的模型（gemma / 图像 / 音乐）上层不会给思考强度，这两个字段一并不发
        interactionsAdapter(api, maxOutput = 8192).complete("sys", listOf(user("hi")))

        @Suppress("UNCHECKED_CAST")
        val config = api.lastRequest?.get("generation_config") as Map<*, *>
        assertFalse(config.containsKey("thinking_level"))
        assertFalse(config.containsKey("thinking_summaries"))
        assertEquals(8192, config["max_output_tokens"])
    }

    @Test
    fun interactions_output_tokens_include_thought_tokens() = runTest {
        val api = FakeApi(interactionResponse())
        val result = interactionsAdapter(api).complete("sys", listOf(user("hi")))

        assertEquals(10, result.inputTokens)
        // total_output_tokens 不含思考，两者相加才是真实输出量
        assertEquals(50, result.outputTokens)
        assertEquals(4, result.cachedInputTokens)
        assertEquals("ok", result.content)
    }

    @Test
    fun interactions_incomplete_status_triggers_continuation() = runTest {
        val api = FakeApi(interactionResponse(status = "incomplete"))
        val result = interactionsAdapter(api).complete("sys", listOf(user("hi")))

        // 撞输出上限的语义从 finishReason=MAX_TOKENS 变成 status=incomplete
        assertTrue(result.isTruncated)
    }

    @Test
    fun interactions_full_url_is_used_verbatim() = runTest {
        val api = FakeApi(interactionResponse())
        interactionsAdapter(api).apply {
            useFullUrl = true
            baseUrl = "https://gw.example.com/gemini/interactions"
        }.complete("sys", listOf(user("hi")))

        assertEquals("https://gw.example.com/gemini/interactions", api.lastUrl)
    }

    @Test
    fun cancellation_neverSwitchesKeyOrEndpointAcrossProtocolsAndStreamModes() = runTest {
        for (interactions in listOf(false, true)) for (streaming in listOf(false, true)) {
            val api = mockk<GeminiApi>()
            val cancellation = CancellationException("caller cancelled")
            coEvery { api.generateContent(any(), any(), any(), any()) } throws cancellation
            coEvery { api.createInteraction(any(), any(), any(), any()) } throws cancellation
            every { api.streamGenerateContent(any(), any(), any(), any()) } throws cancellation
            every { api.streamInteraction(any(), any(), any(), any()) } throws cancellation
            var switches = 0
            val provider = GeminiAdapter(api).apply {
                baseUrl = "https://original.example.test/"
                useResponseApi = interactions
                keySwitcher = { _, _, _ ->
                    switches++
                    KeySwitchOutcome("synthetic-b", 2, 2, "https://other.example.test/")
                }
            }
            val failure = runCatching {
                if (streaming) provider.completeStream("", emptyList()).toList()
                else provider.complete("", emptyList())
            }.exceptionOrNull()
            assertTrue(failure is CancellationException)
            assertEquals(0, switches)
            assertEquals("https://original.example.test/", provider.baseUrl)
        }
    }

    private fun call(body: ResponseBody): Call<ResponseBody> {
        val call = mockk<Call<ResponseBody>>()
        every { call.enqueue(any()) } answers {
            firstArg<Callback<ResponseBody>>().onResponse(call, Response.success(body))
        }
        every { call.cancel() } returns Unit
        every { call.isCanceled } returns false
        return call
    }

    @Test
    fun nativeStream_contentFailureUpdatesFutureEndpointWithoutReplayOrCrossEndpointLearning() = runTest {
        val api = mockk<GeminiApi>()
        val id = "gemini-content-${java.util.UUID.randomUUID()}"
        val aUrl = "https://a.example.test/"
        val bUrl = "https://b.example.test/"
        val failure = StreamApiException("quota_exceeded", "valid levels: low")
        val initial = "data: {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"partial\"}]}}]}\n\n"
        var readerClosed = false
        val reader = object : Reader() {
            private var offset = 0
            override fun read(buffer: CharArray, start: Int, length: Int): Int {
                if (offset >= initial.length) throw failure
                val count = minOf(length, initial.length - offset)
                initial.toCharArray(buffer, start, offset, offset + count)
                offset += count
                return count
            }
            override fun close() { readerClosed = true }
        }
        val failingBody = mockk<ResponseBody>()
        every { failingBody.charStream() } returns reader
        every { failingBody.close() } answers { reader.close() }
        val urls = mutableListOf<String>()
        val bodies = mutableListOf<com.google.gson.JsonObject>()
        every { api.streamGenerateContent(any(), any(), any(), any()) } answers {
            urls += arg<String>(0)
            bodies += Gson().toJsonTree(arg<Any>(3)).asJsonObject
            val expected = if (urls.size == 1) "synthetic-a" else "synthetic-b"
            assertTrue("credential belongs to the attempt", arg<String>(1) == expected)
            assertTrue("placeholder belongs to the attempt", arg<Map<String, String>>(2)["X-Route"] == expected)
            if (urls.size == 1) call(failingBody)
            else call("data: {\"candidates\":[{\"finishReason\":\"STOP\",\"content\":{\"parts\":[{\"text\":\"ok\"}]}}]}\n\n".toResponseBody())
        }
        try {
            val provider = GeminiAdapter(api).apply {
                providerId = id
                model = "gemini-3-flash-preview"
                apiKey = "synthetic-a"
                baseUrl = aUrl
                firstByteTimeoutMs = 0
                maxNetworkRetries = 0
                customHeaders = mapOf("X-Route" to "{{API_KEY}}")
                keySwitcher = { error, _, _ ->
                    org.junit.Assert.assertSame(failure, error)
                    KeySwitchOutcome("synthetic-b", 2, 2, bUrl)
                }
            }
            ReasoningLearning.observe(id, provider.model, IllegalArgumentException("valid levels: medium"), null, bUrl)
            val chunks = mutableListOf<AIStreamChunk>()
            val error = runCatching { provider.completeStream("", emptyList(), reasoningEffort = "high").toList(chunks) }.exceptionOrNull()
            org.junit.Assert.assertSame(failure, error)
            assertEquals(1, urls.size)
            assertTrue(readerClosed)
            assertEquals("partial", chunks.filterIsInstance<AIStreamChunk.TextDelta>().single().text)
            assertFalse(chunks.any { it is AIStreamChunk.KeySwitched || it is AIStreamChunk.Retrying || it is AIStreamChunk.Final })
            assertEquals(bUrl, provider.baseUrl)
            assertEquals(listOf(ReasoningEffort.LOW), ReasoningLearning.recall(id, provider.model, aUrl)?.levels)
            assertEquals(listOf(ReasoningEffort.MEDIUM), ReasoningLearning.recall(id, provider.model, bUrl)?.levels)
            val next = provider.completeStream("", emptyList(), reasoningEffort = "high").toList()
            assertEquals("ok", next.filterIsInstance<AIStreamChunk.Final>().single().response.content)
            assertEquals(listOf(aUrl + "v1beta/models/${provider.model}:streamGenerateContent?alt=sse", bUrl + "v1beta/models/${provider.model}:streamGenerateContent?alt=sse"), urls)
            assertEquals(listOf("high", "medium"), bodies.map { it.getAsJsonObject("generationConfig").getAsJsonObject("thinkingConfig")["thinkingLevel"].asString })
        } finally {
            ReasoningLearning.clear(id)
        }
    }
}
