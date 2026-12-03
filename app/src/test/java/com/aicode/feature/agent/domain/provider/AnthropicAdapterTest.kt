package com.aicode.feature.agent.domain.provider

import com.aicode.core.network.HttpRequestBodyTransformed
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.anthropic.AnthropicContentBlock
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessage
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageRequest
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageResponse
import com.aicode.feature.agent.data.remote.anthropic.AnthropicStopDetails
import com.aicode.feature.agent.data.remote.anthropic.AnthropicUsage
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolResult
import com.google.gson.Gson
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.toList
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Call
import retrofit2.HttpException
import retrofit2.Response

class AnthropicAdapterTest {
    @Before
    fun setUp() {
        mockkObject(FileLogger)
        every { FileLogger.w(any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        unmockkObject(FileLogger)
    }

    /** 捕获实际上送的请求体，并返回可配置的响应。 */
    private class FakeApi(var response: AnthropicMessageResponse) : AnthropicApi {
        var lastRequest: AnthropicMessageRequest? = null
        var failure: Throwable? = null
        var calls = 0

        override suspend fun createMessage(
            url: String,
            apiKey: String,
            version: String,
            extraHeaders: Map<String, String>,
            request: AnthropicMessageRequest
        ): AnthropicMessageResponse {
            lastRequest = request
            calls++
            failure?.let { throw it }
            return response
        }

        override fun streamMessage(
            url: String,
            apiKey: String,
            version: String,
            extraHeaders: Map<String, String>,
            request: AnthropicMessageRequest
        ): Call<ResponseBody> = throw UnsupportedOperationException("本测试只覆盖非流式路径")
    }

    private fun response(
        content: List<AnthropicContentBlock> = listOf(AnthropicContentBlock(type = "text", text = "ok")),
        stopReason: String? = "end_turn",
        stopDetails: AnthropicStopDetails? = null,
        usage: AnthropicUsage = AnthropicUsage(input_tokens = 10, output_tokens = 5)
    ) = AnthropicMessageResponse(
        id = "msg_1",
        type = "message",
        role = "assistant",
        content = content,
        model = "claude-3-5-sonnet-20241022",
        stop_reason = stopReason,
        stop_sequence = null,
        stop_details = stopDetails,
        usage = usage
    )

    private fun adapter(api: FakeApi, maxOutput: Int? = null): AnthropicAdapter =
        AnthropicAdapter(api).apply {
            apiKey = "k"
            maxOutputTokens = maxOutput
            maxNetworkRetries = 0
        }

    private fun blocksOf(request: AnthropicMessageRequest?, role: String): List<AnthropicContentBlock> {
        val message = request?.messages?.first { it.role == role } ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        return message.content as? List<AnthropicContentBlock> ?: emptyList()
    }

    private fun toolCall(id: String) = ToolCall(id = id, name = "readFile", arguments = JsonObject(emptyMap()))

    @Test
    fun max_tokens_uses_model_metadata_output_limit() = runTest {
        val api = FakeApi(response())
        adapter(api, maxOutput = 64000).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        assertEquals(64000, api.lastRequest?.max_tokens)
    }

    @Test
    fun max_tokens_falls_back_when_metadata_missing() = runTest {
        val api = FakeApi(response())
        adapter(api, maxOutput = null).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        assertEquals(16384, api.lastRequest?.max_tokens)
    }

    @Test
    fun max_tokens_leaves_room_for_content_above_thinking_budget() = runTest {
        val api = FakeApi(response())
        // 元数据上限比思考预算还小时不能直接用：max_tokens 必须大于 budget_tokens，否则服务端 400。
        adapter(api, maxOutput = 2048).complete(
            "sys",
            listOf(AgentMessage.UserMessage(content = "hi")),
            reasoningEffort = "high"
        )

        assertEquals(8192, api.lastRequest?.thinking?.budget_tokens)
        assertEquals(8192 + 4096, api.lastRequest?.max_tokens)
    }

    @Test
    fun thinking_and_redacted_blocks_are_snapshotted_in_order() = runTest {
        val api = FakeApi(
            response(
                content = listOf(
                    AnthropicContentBlock(type = "thinking", thinking = "先想想", signature = "sig-a"),
                    AnthropicContentBlock(type = "redacted_thinking", data = "opaque-blob"),
                    AnthropicContentBlock(type = "thinking", thinking = "再想想", signature = "sig-b"),
                    AnthropicContentBlock(type = "text", text = "答案")
                )
            )
        )
        val result = adapter(api).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        assertEquals("答案", result.content)
        // 思考文本仍拼接给 UI 展示，但回传用的快照必须保留三个原始块及其顺序。
        assertEquals("先想想再想想", result.reasoning)
        val snapshot = result.thinkingBlocksJson
        assertTrue(snapshot != null && snapshot.contains("opaque-blob"))
        assertEquals(
            listOf("thinking", "redacted_thinking", "thinking"),
            Regex("\"type\":\"(\\w+)\"").findAll(snapshot!!).map { it.groupValues[1] }.toList()
        )
    }

    @Test
    fun stop_details_and_cache_creation_are_surfaced() = runTest {
        val api = FakeApi(
            response(
                content = emptyList(),
                stopReason = "refusal",
                stopDetails = AnthropicStopDetails(type = "refusal", explanation = "违反使用政策"),
                usage = AnthropicUsage(
                    input_tokens = 10,
                    output_tokens = 0,
                    cache_read_input_tokens = 7,
                    cache_creation_input_tokens = 3
                )
            )
        )
        val result = adapter(api).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        // 拒答时正文为空，只有 stop_details 里有可展示的理由。
        assertEquals("违反使用政策", result.stopDetail)
        assertTrue(result.isAborted)
        assertEquals(7, result.cachedInputTokens)
        assertEquals(3, result.cacheCreationTokens)
    }

    @Test
    fun assistant_history_replays_thinking_snapshot_verbatim() = runTest {
        val api = FakeApi(response())
        val snapshot = """[{"type":"thinking","thinking":"上轮思考","signature":"sig-a"},""" +
            """{"type":"redacted_thinking","data":"opaque-blob"}]"""
        adapter(api).complete(
            "sys",
            listOf(
                AgentMessage.UserMessage(content = "hi"),
                AgentMessage.AssistantMessage(
                    content = "上轮回答",
                    reasoning = "上轮思考",
                    signature = "sig-a",
                    thinkingBlocksJson = snapshot
                )
            )
        )

        val blocks = blocksOf(api.lastRequest, "assistant")
        assertEquals(listOf("thinking", "redacted_thinking", "text"), blocks.map { it.type })
        assertEquals("opaque-blob", blocks[1].data)
        assertEquals("sig-a", blocks[0].signature)
    }

    @Test
    fun assistant_history_falls_back_to_signature_block_without_snapshot() = runTest {
        val api = FakeApi(response())
        adapter(api).complete(
            "sys",
            listOf(
                AgentMessage.UserMessage(content = "hi"),
                // 旧数据/备份恢复只有 signature，没有原生快照。
                AgentMessage.AssistantMessage(
                    content = "上轮回答",
                    reasoning = "上轮思考",
                    signature = "sig-a"
                )
            )
        )

        val blocks = blocksOf(api.lastRequest, "assistant")
        assertEquals(listOf("thinking", "text"), blocks.map { it.type })
        assertEquals("上轮思考", blocks[0].thinking)
        assertNull(blocks[0].data)
    }

    @Test
    fun assistant_history_sends_no_thinking_block_when_nothing_stored() = runTest {
        val api = FakeApi(response())
        adapter(api).complete(
            "sys",
            listOf(
                AgentMessage.UserMessage(content = "hi"),
                AgentMessage.AssistantMessage(content = "上轮回答")
            )
        )

        val blocks = blocksOf(api.lastRequest, "assistant")
        assertEquals(listOf("text"), blocks.map { it.type })
    }

    @Test
    fun parallel_tool_results_go_into_one_user_message() = runTest {
        val api = FakeApi(response())
        adapter(api).complete(
            "sys",
            listOf(
                AgentMessage.UserMessage(content = "hi"),
                AgentMessage.AssistantMessage(
                    content = "并行读两个文件",
                    toolCalls = listOf(toolCall("c1"), toolCall("c2"))
                ),
                AgentMessage.ToolResultMessage(id = "c1", toolName = "readFile", result = "a"),
                AgentMessage.ToolResultMessage(id = "c2", toolName = "readFile", result = "b")
            )
        )

        // 两个 tool_result 拆成两条 user 消息时，不合并连续 user 轮的网关会报
        // "tool_use ids were found without tool_result blocks immediately after"。
        val messages = api.lastRequest!!.messages
        assertEquals(listOf("user", "assistant", "user"), messages.map { it.role })
        @Suppress("UNCHECKED_CAST")
        val resultBlocks = messages.last().content as List<AnthropicContentBlock>
        assertEquals(listOf("tool_result", "tool_result"), resultBlocks.map { it.type })
        assertEquals(listOf("c1", "c2"), resultBlocks.map { it.tool_use_id })
    }

    @Test
    fun user_message_keeps_cache_breakpoint_on_last_text_block() = runTest {
        val api = FakeApi(response())
        adapter(api).complete("sys", listOf(AgentMessage.UserMessage(content = "hi")))

        val user: AnthropicMessage = api.lastRequest!!.messages.last { it.role == "user" }
        @Suppress("UNCHECKED_CAST")
        val blocks = user.content as List<AnthropicContentBlock>
        assertEquals("ephemeral", blocks.last().cache_control?.get("type"))
    }

    @Test
    fun signature_error_maps_final_request_indices_after_skips_and_tool_result_merge() = runTest {
        val raw = errorBody("messages.3.content.1: Invalid `signature` in `thinking` block")
        val httpError = httpError(raw)
        val api = FakeApi(response()).apply { failure = httpError }
        val adapter = adapter(api)
        var keySwitches = 0
        adapter.keySwitcher = { _, _, _ ->
            keySwitches++
            KeySwitchOutcome("replacement", 2, 2)
        }

        val error = try {
            adapter.complete("sys", mappedHistory())
            throw AssertionError("Expected signature recovery")
        } catch (e: ThinkingSignatureInvalidException) {
            e
        }

        assertEquals(listOf("assistant-a", "assistant-b"), error.sourceMessageIds)
        assertEquals("assistant-b", error.fromMessageId)
        assertEquals(raw, error.upstreamErrorBody)
        assertSame(httpError, error.cause)
        assertEquals(1, api.calls)
        assertEquals(0, keySwitches)
        assertEquals("k", adapter.apiKey)
        assertEquals(listOf("user", "assistant", "user", "assistant", "user", "assistant"), api.lastRequest!!.messages.map { it.role })
        assertEquals(listOf("c1", "c2"), contentBlocks(api.lastRequest!!.messages[2]).map { it.tool_use_id })
        assertEquals(listOf("redacted_thinking", "thinking", "text"), contentBlocks(api.lastRequest!!.messages[3]).map { it.type })
    }

    @Test
    fun masked_signature_error_uses_only_thinking_blocks_actually_sent_in_request() = runTest {
        val api = FakeApi(response()).apply {
            failure = httpError(errorBody("messages.[REDACTED].content.[REDACTED]: Invalid signature in thinking block"))
        }
        val history = mappedHistory() + AgentMessage.AssistantMessage(
            id = "shadowed-signature",
            content = "answer",
            signature = "unused-legacy-signature",
            thinkingBlocksJson = """[{"type":"text","text":"snapshot has no thinking"}]"""
        )

        val error = try {
            adapter(api).complete("sys", history)
            throw AssertionError("Expected signature recovery")
        } catch (e: ThinkingSignatureInvalidException) {
            e
        }

        assertEquals(listOf("assistant-a", "assistant-b"), error.sourceMessageIds)
        assertNull(error.fromMessageId)
        assertEquals(1, api.calls)
    }

    @Test
    fun transformed_request_signature_errors_keep_http_body_without_recovery_key_switch_or_retry() = runTest {
        for (prefix in listOf("messages.3.content.1: ", "", "messages.[REDACTED].content.[REDACTED]: ")) {
            val raw = errorBody(prefix + "Invalid `signature` in `thinking` block")
            val httpError = transformedHttpError(raw)
            val api = FakeApi(response()).apply { failure = httpError }
            val adapter = adapter(api).apply { maxNetworkRetries = 2 }
            var keySwitches = 0
            adapter.keySwitcher = { _, _, _ -> keySwitches++; null }

            val error = try {
                adapter.complete("sys", mappedHistory())
                throw AssertionError("Expected HTTP error for transformed request")
            } catch (e: EnrichedHttpException) {
                e
            }

            assertEquals(400, error.statusCode)
            assertEquals(raw, error.upstreamErrorBody)
            assertSame(httpError, error.cause)
            assertSame(HttpRequestBodyTransformed, httpError.response()!!.raw().request.tag(HttpRequestBodyTransformed::class.java))
            assertEquals(1, api.calls)
            assertEquals(0, keySwitches)
            assertEquals("k", adapter.apiKey)
        }
    }

    @Test
    fun invalid_or_non_thinking_positions_keep_http_diagnostics_without_switching_key() = runTest {
        for (position in listOf("messages.0.content.0", "messages.2.content.0", "messages.5.content.0", "messages.3.content.2", "messages.99.content.0")) {
            val raw = errorBody("$position: Invalid signature in thinking block")
            val httpError = httpError(raw)
            val api = FakeApi(response()).apply { failure = httpError }
            val adapter = adapter(api)
            var keySwitches = 0
            adapter.keySwitcher = { _, _, _ -> keySwitches++; null }

            val error = try {
                adapter.complete("sys", mappedHistory())
                throw AssertionError("Expected HTTP error for $position")
            } catch (e: EnrichedHttpException) {
                e
            }

            assertSame(httpError, error.cause)
            assertEquals(raw, error.upstreamErrorBody)
            assertTrue(error.message!!.contains("Invalid signature in thinking block"))
            assertEquals(1, api.calls)
            assertEquals(0, keySwitches)
        }
    }

    @Test
    fun ordinary_400_still_reaches_key_failure_callback_with_raw_body_available() = runTest {
        val raw = errorBody("Invalid model name")
        val httpError = httpError(raw)
        val api = FakeApi(response()).apply { failure = httpError }
        val adapter = adapter(api)
        var keySwitches = 0
        adapter.keySwitcher = { error, _, _ ->
            keySwitches++
            assertSame(httpError, error)
            assertEquals(raw, error.extractRawErrorBody())
            null
        }

        val error = try {
            adapter.complete("sys", mappedHistory())
            throw AssertionError("Expected ordinary HTTP error")
        } catch (e: EnrichedHttpException) {
            e
        }

        assertEquals(1, keySwitches)
        assertEquals(1, api.calls)
        assertEquals(raw, error.upstreamErrorBody)
    }

    @Test
    fun cancellation_does_not_switch_key_or_become_signature_recovery() = runTest {
        val cancellation = CancellationException("cancelled")
        val api = FakeApi(response()).apply { failure = cancellation }
        val adapter = adapter(api)
        var keySwitches = 0
        adapter.keySwitcher = { _, _, _ -> keySwitches++; null }

        try {
            adapter.complete("sys", mappedHistory())
            throw AssertionError("Expected cancellation")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }

        assertEquals(0, keySwitches)
        assertEquals(1, api.calls)
    }

    @Test
    fun latest_merged_tool_result_gets_one_top_level_breakpoint_within_budget() = runTest {
        val api = FakeApi(response())
        val tools = listOf(fakeTool("readFile"), fakeTool("list"))
        adapter(api).complete(
            "sys",
            listOf(
                AgentMessage.UserMessage(content = "hi"),
                AgentMessage.AssistantMessage(
                    content = "",
                    reasoning = "thought",
                    signature = "sig",
                    toolCalls = listOf(toolCall("c1"), toolCall("c2"))
                ),
                AgentMessage.ToolResultMessage(id = "c1", toolName = "readFile", result = "a"),
                AgentMessage.ToolResultMessage(id = "c2", toolName = "readFile", result = "b", images = listOf(image()))
            ),
            tools
        )

        val request = api.lastRequest!!
        val resultBlocks = contentBlocks(request.messages.last())
        assertEquals(listOf("tool_result", "tool_result"), resultBlocks.map { it.type })
        assertNull(resultBlocks.first().cache_control)
        assertEquals("ephemeral", resultBlocks.last().cache_control?.get("type"))
        @Suppress("UNCHECKED_CAST")
        val nested = resultBlocks.last().content as List<AnthropicContentBlock>
        assertTrue(nested.all { it.cache_control == null })
        assertTrue(contentBlocks(request.messages[1]).all { it.cache_control == null })
        assertTrue(contentBlocks(request.messages.first()).all { it.cache_control == null })
        assertNull(request.tools!!.first().cache_control)
        assertEquals("ephemeral", request.tools!!.last().cache_control?.get("type"))
        val serialized = Gson().toJson(request)
        assertEquals(3, Regex("\"cache_control\"").findAll(serialized).count())
        assertTrue(Regex("\"cache_control\"").findAll(serialized).count() <= 4)
    }

    @Test
    fun image_only_user_uses_image_breakpoint_and_nonempty_text_still_takes_priority() = runTest {
        for (text in listOf("", "look")) {
            val api = FakeApi(response())
            adapter(api).complete("sys", listOf(AgentMessage.UserMessage(content = text, images = listOf(image()))))

            val blocks = contentBlocks(api.lastRequest!!.messages.single())
            val marked = blocks.single { it.cache_control != null }
            assertEquals(if (text.isEmpty()) "image" else "text", marked.type)
            assertEquals(1, blocks.count { it.cache_control != null })
        }
    }

    @Test
    fun empty_user_text_is_not_marked_as_cache_breakpoint() = runTest {
        val api = FakeApi(response())
        adapter(api).complete("sys", listOf(AgentMessage.UserMessage(content = "  ")))

        assertFalse(Gson().toJson(api.lastRequest!!.messages).contains("cache_control"))
    }

    @Test
    fun disabling_cache_breakpoints_removes_all_explicit_breakpoints() = runTest {
        val api = FakeApi(response())
        adapter(api).apply { cacheBreakpointsEnabled = false }.complete("sys", mappedHistory(), listOf(fakeTool("readFile")))

        assertFalse(Gson().toJson(api.lastRequest).contains("cache_control"))
    }

    private fun mappedHistory(): List<AgentMessage> = listOf(
        AgentMessage.UserMessage(content = "hi"),
        AgentMessage.ToolResultMessage(id = "orphan", toolName = "readFile", result = "ignored"),
        AgentMessage.AssistantMessage(id = "empty", content = ""),
        AgentMessage.ToolResultMessage(id = "orphan-2", toolName = "readFile", result = "ignored"),
        AgentMessage.AssistantMessage(id = "assistant-a", content = "", reasoning = "a", signature = "sig-a", toolCalls = listOf(toolCall("c1"), toolCall("c2"))),
        AgentMessage.ToolResultMessage(id = "c1", toolName = "readFile", result = "a"),
        AgentMessage.ToolResultMessage(id = "c2", toolName = "readFile", result = "b"),
        AgentMessage.AssistantMessage(id = "empty-2", content = ""),
        AgentMessage.AssistantMessage(
            id = "assistant-b",
            content = "answer",
            thinkingBlocksJson = """[{"type":"redacted_thinking","data":"opaque"},{"type":"thinking","thinking":"b","signature":"sig-b"}]"""
        ),
        AgentMessage.UserMessage(content = "continue"),
        AgentMessage.AssistantMessage(id = "plain", content = "plain answer")
    )

    private fun errorBody(message: String) = Gson().toJson(mapOf("error" to mapOf("message" to message)))

    private fun httpError(raw: String) = HttpException(Response.error<Any>(400, raw.toResponseBody("application/json".toMediaType())))

    private fun transformedHttpError(raw: String): HttpException {
        val request = Request.Builder()
            .url("https://example.com/v1/messages")
            .tag(HttpRequestBodyTransformed::class.java, HttpRequestBodyTransformed)
            .build()
        val rawResponse = okhttp3.Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(400)
            .message("Bad Request")
            .build()
        return HttpException(Response.error<Any>(raw.toResponseBody("application/json".toMediaType()), rawResponse))
    }

    @Suppress("UNCHECKED_CAST")
    private fun contentBlocks(message: AnthropicMessage): List<AnthropicContentBlock> =
        message.content as? List<AnthropicContentBlock> ?: emptyList()

    private fun image() = AgentImage("image/png", "test-image")

    private fun fakeTool(toolName: String) = object : AgentTool() {
        override val name = toolName
        override val description = toolName
        override val parameters = emptyMap<String, ToolParameter>()
        override suspend fun execute(args: Map<String, JsonElement>) = ToolResult.Success(JsonNull)
    }

    @Test(timeout = 15_000)
    fun keyEndpointSwitch_rebuildsBudgetAndMaxTokensWithCacheDisabled() = kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) {
        for (streaming in listOf(false, true)) {
            val reply = if (streaming) {
                KeyRoutingWireFixture.Reply("data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"ok\"}}\n\ndata: {\"type\":\"message_stop\"}\n\n", streaming = true)
            } else KeyRoutingWireFixture.Reply(Gson().toJson(response()))
            val id = "anthropic-budget-${java.util.UUID.randomUUID()}"
            try {
                KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"rejected\"}}", 401)).use { a ->
                    KeyRoutingWireFixture(reply).use { b ->
                        val aUrl = a.baseUrl + "budget-a/"
                        val bUrl = b.baseUrl + "budget-b/"
                        val modelId = "claude-sonnet-4-5"
                        ReasoningLearning.observe(id, modelId, IllegalArgumentException("valid levels: low"), null, bUrl)
                        val provider = AnthropicAdapter(a.api(AnthropicApi::class.java)).apply {
                            providerId = id
                            model = modelId
                            apiKey = "synthetic-a"
                            baseUrl = aUrl
                            maxOutputTokens = 2_048
                            maxNetworkRetries = 0
                            firstByteTimeoutMs = 3_000
                            temperature = 0.7f
                            cacheBreakpointsEnabled = false
                            keySwitcher = { _, _, _ -> KeySwitchOutcome("synthetic-b", 2, 2, bUrl) }
                        }
                        if (streaming) provider.completeStream("sys", listOf(AgentMessage.UserMessage(content = "hi")), reasoningEffort = "high").toList()
                        else provider.complete("sys", listOf(AgentMessage.UserMessage(content = "hi")), reasoningEffort = "high")
                        val first = a.requests().single()
                        val second = b.requests().single()
                        assertEquals("/budget-a/v1/messages", first.path)
                        assertEquals("/budget-b/v1/messages", second.path)
                        assertEquals(8_192, first.body.getAsJsonObject("thinking")["budget_tokens"].asInt)
                        assertEquals(12_288, first.body["max_tokens"].asInt)
                        assertEquals(1_024, second.body.getAsJsonObject("thinking")["budget_tokens"].asInt)
                        assertEquals(5_120, second.body["max_tokens"].asInt)
                        for (request in listOf(first, second)) {
                            assertFalse(request.body.has("temperature"))
                            assertFalse(request.body.toString().contains("cache_control"))
                        }
                    }
                }
            } finally {
                ReasoningLearning.clear(id)
            }
        }
    }

    @Test(timeout = 15_000)
    fun strictStreamCapPreservesExactThinkingBoundaryAndLegacyFourArgumentBehavior() = kotlinx.coroutines.runBlocking {
        val reply = KeyRoutingWireFixture.Reply("data: {\"type\":\"message_stop\"}\n\n", streaming = true)
        KeyRoutingWireFixture(reply, reply).use { wire ->
            val provider = AnthropicAdapter(wire.api(AnthropicApi::class.java)).apply {
                baseUrl = wire.baseUrl
                model = "claude-sonnet-4-5"
                apiKey = "synthetic-key"
                maxOutputTokens = 64_000
                maxNetworkRetries = 0
            }
            val messages = listOf(AgentMessage.UserMessage(content = "hi"))
            val bounded = provider.completeStream("sys", messages, emptyList(), "high", 12_288)
            val rejected = provider.completeStream("sys", messages, emptyList(), "high", 12_287)
            val failure = runCatching { rejected.toList() }.exceptionOrNull()
            assertTrue(failure is AnthropicAdapter.OutputBudgetExceededException)
            assertEquals(12_287, (failure as AnthropicAdapter.OutputBudgetExceededException).availableTokens)
            assertEquals(12_288L, failure.requiredTokens)
            assertTrue(wire.requests().isEmpty())
            bounded.toList()
            assertEquals(12_288, wire.requests().single().body["max_tokens"].asInt)
            assertEquals(8_192, wire.requests().single().body.getAsJsonObject("thinking")["budget_tokens"].asInt)
            provider.maxOutputTokens = 2_048
            provider.completeStream("sys", messages, emptyList(), "high").toList()
            assertEquals(12_288, wire.requests()[1].body["max_tokens"].asInt)
            assertEquals(2_048, provider.maxOutputTokens)
        }
    }

    @Test(timeout = 15_000)
    fun strictCapIsCheckedAgainBeforeSendingToAKeyEndpointWithALargerThinkingBudget() = kotlinx.coroutines.runBlocking {
        val id = "anthropic-strict-cap-${java.util.UUID.randomUUID()}"
        val modelId = "claude-sonnet-4-5"
        try {
            KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("{\"error\":{\"message\":\"rejected\"}}", 401)).use { a ->
                KeyRoutingWireFixture(KeyRoutingWireFixture.Reply("data: {\"type\":\"message_stop\"}\n\n", streaming = true)).use { b ->
                    ReasoningLearning.observe(id, modelId, IllegalArgumentException("valid levels: low"), null, a.baseUrl)
                    var switches = 0
                    val provider = AnthropicAdapter(a.api(AnthropicApi::class.java)).apply {
                        providerId = id
                        model = modelId
                        baseUrl = a.baseUrl
                        apiKey = "synthetic-a"
                        maxOutputTokens = 64_000
                        maxNetworkRetries = 0
                        keySwitcher = { _, _, _ ->
                            switches++
                            KeySwitchOutcome("synthetic-b", 2, 2, b.baseUrl)
                        }
                    }
                    val failure = runCatching {
                        provider.completeStream("sys", listOf(AgentMessage.UserMessage(content = "hi")),
                            emptyList(), "high", 6_000).toList()
                    }.exceptionOrNull()
                    assertTrue(failure is AnthropicAdapter.OutputBudgetExceededException)
                    assertEquals(6_000, (failure as AnthropicAdapter.OutputBudgetExceededException).availableTokens)
                    assertEquals(12_288L, failure.requiredTokens)
                    val sent = a.requests().single().body
                    assertEquals(6_000, sent["max_tokens"].asInt)
                    assertEquals(1_024, sent.getAsJsonObject("thinking")["budget_tokens"].asInt)
                    assertEquals(1, switches)
                    assertTrue(b.requests().isEmpty())
                    assertEquals(64_000, provider.maxOutputTokens)
                }
            }
        } finally {
            ReasoningLearning.clear(id)
        }
    }

    @Test
    fun cancellation_neverSwitchesKeyOrEndpointForCompleteAndStream() = runTest {
        for (streaming in listOf(false, true)) {
            val api = mockk<AnthropicApi>()
            val cancellation = CancellationException("caller cancelled")
            coEvery { api.createMessage(any(), any(), any(), any(), any()) } throws cancellation
            every { api.streamMessage(any(), any(), any(), any(), any()) } throws cancellation
            var switches = 0
            val provider = AnthropicAdapter(api).apply {
                baseUrl = "https://original.example.test/"
                apiKey = "synthetic-a"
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
}
