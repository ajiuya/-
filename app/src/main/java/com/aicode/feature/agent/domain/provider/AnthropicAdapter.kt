package com.aicode.feature.agent.domain.provider

import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageRequest
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessage
import com.aicode.feature.agent.data.remote.anthropic.AnthropicContentBlock
import com.aicode.feature.agent.data.remote.anthropic.AnthropicThinkingConfig
import com.aicode.feature.agent.data.remote.anthropic.AnthropicOutputConfig
import com.aicode.feature.agent.data.remote.anthropic.AnthropicToolDefinition
import com.aicode.core.util.AILogger
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.ReasoningCapability
import com.aicode.feature.agent.domain.model.ReasoningWire
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.modelToolResultText
import com.aicode.feature.settings.domain.model.DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.model.defaultProviderApiPath
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import javax.inject.Inject
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

class AnthropicAdapter @Inject constructor(
    private val api: AnthropicApi
) : AIProvider {

    override var apiKey = ""
    override var keyEntry: ProviderKey? = null
    override var keySwitcher: (suspend (Throwable, String, Set<String>) -> KeySwitchOutcome?)? = null
    override var baseUrl = "https://api.anthropic.com/"
    override var useFullUrl = false
    override var useResponseApi = false
    override var model = "claude-3-5-sonnet-20241022"
    override var providerId = ""
    override var requestConcurrencyLimiter: ProviderRequestConcurrencyLimiter? = null
    override var maxConcurrentRequests: Int = DEFAULT_PROVIDER_MAX_CONCURRENT_REQUESTS
    override var logSessionId: String? = null
    override var firstByteTimeoutMs: Long = FIRST_BYTE_TIMEOUT_MS
    override var streamIdleTimeoutMs: Long = 0L
    override var maxNetworkRetries: Int = MAX_NETWORK_RETRIES

    /** 是否启用显式缓存断点（cache_control）。默认开启；第三方兼容网关严格校验未知字段时由设置项关闭。 */
    var cacheBreakpointsEnabled: Boolean = true

    internal fun compactionPeer() = AnthropicAdapter(api).also { it.cacheBreakpointsEnabled = cacheBreakpointsEnabled }

    /** 自定义请求头：占位符替换后写出，完全覆盖同名默认头。 */
    override var customHeaders: Map<String, String> = emptyMap()

    override var maxOutputTokens: Int? = null
    override var requestOutputTokenLimit: Int? = null

    /** 当前模型的思考能力，由工作流按元数据注入；null 时由 [ReasoningResolver] 按模型名兜底。 */
    override var reasoningCapability: ReasoningCapability? = null

    // null 时请求体不带 temperature（Gson 跳过 null 字段），交由服务端默认；开启 thinking 时官方要求必须不带。
    override var temperature: Float? = null

    private fun extraHeaders(key: String): Map<String, String> =
        resolveCustomHeaders(customHeaders, logSessionId, key)

    private fun resolveApiUrl(endpoint: String): String =
        if (useFullUrl) endpoint else joinUrl(endpoint, defaultProviderApiPath(ProviderType.ANTHROPIC))

    override suspend fun complete(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?
    ): AIResponse = withRequestPermit {
        completeRequest(systemPrompt, messages, tools, reasoningEffort)
    }

    private suspend fun completeRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?
    ): AIResponse {
        val converted = convertToAnthropicMessages(messages, cacheBreakpointsEnabled)

        val toolDefs = tools.takeIf { it.isNotEmpty() }?.mapIndexed { index, tool ->
            AnthropicToolDefinition(
                name = tool.name,
                description = tool.description,
                input_schema = tool.toModelJsonSchema(),
                // 断点预算有限（每请求最多 4 个），tools 只打最后一个。
                cache_control = if (cacheBreakpointsEnabled && index == tools.lastIndex) CACHE_BREAKPOINT else null
            )
        }

        var requestBaseUrl = baseUrl
        var attemptBaseUrl = requestBaseUrl
        val url = resolveApiUrl(requestBaseUrl)
        fun buildRequest(endpoint: String): AnthropicMessageRequest {
            val (thinking, outputConfig) = buildThinkingConfig(reasoningEffort, endpoint)
            return AnthropicMessageRequest(
                model = model,
                messages = converted.messages,
                system = buildSystemPayload(systemPrompt),
                max_tokens = resolveMaxTokens(thinking, requestOutputTokenLimit),
                temperature = if (thinking != null) null else temperature,
                thinking = thinking,
                output_config = outputConfig,
                tools = toolDefs,
                stream = false
            )
        }
        var request = buildRequest(requestBaseUrl)
        val seq = AILogger.logRequest(logSessionId, "Anthropic", model, "POST", url, request)

        val triedKeys = mutableSetOf(currentKeyId())
        val response = try {
            retryStaircase(
                maxRetries = maxNetworkRetries,
                onKeyFailure = { e, _ ->
                    val signatureError = e.thinkingSignatureError()
                    if (signatureError != null) {
                        signatureError.toException(converted.thinkingSources, e)?.let { throw it }
                        false
                    } else {
                        switchKeyOnFailure(e, triedKeys) != null
                    }
                }
            ) {
                val endpoint = baseUrl
                val key = apiKey
                attemptBaseUrl = endpoint
                if (endpoint != requestBaseUrl) {
                    request = buildRequest(endpoint)
                    requestBaseUrl = endpoint
                }
                api.createMessage(url = resolveApiUrl(endpoint), apiKey = key, extraHeaders = extraHeaders(key), request = request)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Anthropic", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            observeReasoningError(enriched, attemptBaseUrl)
            throw enriched
        }
        AILogger.logResponse(logSessionId, "Anthropic", response, seq)

        var contentText = ""
        var thinkingText = ""
        var signature: String? = null
        val toolCalls = mutableListOf<ToolCall>()
        // thinking / redacted_thinking 块按返回原序原样留存，回传时不得修改也不得重排。
        val thinkingBlocks = mutableListOf<AnthropicContentBlock>()

        for (block in response.content) {
            when (block.type) {
                "text" -> contentText += block.text ?: ""
                "thinking" -> {
                    thinkingText += block.thinking ?: ""
                    signature = block.signature ?: signature
                    thinkingBlocks.add(block)
                }
                "redacted_thinking" -> thinkingBlocks.add(block)
                "tool_use" -> {
                    val arguments = block.input?.let { mapToJson(it) } ?: JsonObject(emptyMap())
                    toolCalls.add(
                        ToolCall(
                            id = block.id ?: "",
                            name = block.name ?: "",
                            arguments = arguments
                        )
                    )
                }
            }
        }

        return AIResponse(content = contentText, toolCalls = toolCalls, stopReason = response.stop_reason, stopDetail = response.stop_details?.explanation, reasoning = thinkingText.ifEmpty { null }, signature = signature, thinkingBlocksJson = encodeThinkingBlocks(thinkingBlocks), inputTokens = totalInputTokens(response.usage.input_tokens, response.usage.cache_read_input_tokens, response.usage.cache_creation_input_tokens), outputTokens = response.usage.output_tokens, cachedInputTokens = response.usage.cache_read_input_tokens ?: 0, cacheCreationTokens = response.usage.cache_creation_input_tokens ?: 0)
    }

    // 必须用 channelFlow + send（而非 flow + emit）：首字节超时靠取消 attempt 作用域实现，
    // 取消信号可能落在挂起的 emit 上；flow{} 里恢复后再次 emit（如 Retrying/KeySwitched）会触发
    // kotlinx.coroutines 的 Flow 异常透明性违规（IllegalStateException），channel 的 send 不受该检查约束。
    override fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?
    ): Flow<AIStreamChunk> = completeStream(systemPrompt, messages, tools, reasoningEffort, requestOutputTokenLimit)

    internal fun completeStream(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        requestOutputTokenLimit: Int?
    ): Flow<AIStreamChunk> = flow {
        withRequestPermit(
            onQueued = { emit(AIStreamChunk.RequestQueued(it)) },
            onAdmitted = { emit(AIStreamChunk.RequestStarted) }
        ) {
            emitAll(completeStreamRequest(systemPrompt, messages, tools, reasoningEffort, requestOutputTokenLimit))
        }
    }

    private fun completeStreamRequest(
        systemPrompt: String,
        messages: List<AgentMessage>,
        tools: List<AgentTool>,
        reasoningEffort: String?,
        requestOutputTokenLimit: Int?
    ): Flow<AIStreamChunk> = channelFlow {
        val converted = convertToAnthropicMessages(messages, cacheBreakpointsEnabled)
        val toolDefs = tools.takeIf { it.isNotEmpty() }?.mapIndexed { index, tool ->
            AnthropicToolDefinition(
                name = tool.name,
                description = tool.description,
                input_schema = tool.toModelJsonSchema(),
                cache_control = if (cacheBreakpointsEnabled && index == tools.lastIndex) CACHE_BREAKPOINT else null
            )
        }

        var requestBaseUrl = baseUrl
        var attemptBaseUrl = requestBaseUrl
        val url = resolveApiUrl(requestBaseUrl)
        fun buildRequest(endpoint: String): AnthropicMessageRequest {
            val (thinking, outputConfig) = buildThinkingConfig(reasoningEffort, endpoint)
            return AnthropicMessageRequest(
                model = model,
                messages = converted.messages,
                system = buildSystemPayload(systemPrompt),
                max_tokens = resolveMaxTokens(thinking, requestOutputTokenLimit),
                temperature = if (thinking != null) null else temperature,
                thinking = thinking,
                output_config = outputConfig,
                tools = toolDefs,
                stream = true
            )
        }
        var request = buildRequest(requestBaseUrl)
        val seq = AILogger.logRequest(logSessionId, "Anthropic", model, "POST", url, request)
        // 原始 SSE 分批落盘（见 AILogger.beginRawSse），本轮结束在 finally 收尾。
        val sseLog = AILogger.beginRawSse(logSessionId, "Anthropic", seq)

        // 仅首个有效内容到达前可自动重试；已有输出的流断开直接失败，避免重放。
        val triedKeys = mutableSetOf(currentKeyId())
        var contentObserved = false
        try {
            streamWithStaircaseRetry(
                maxRetries = maxNetworkRetries,
                onKeyFailure = { e, canRetry ->
                    if (e is OutputBudgetExceededException) throw e
                    val signatureError = e.thinkingSignatureError()
                    if (signatureError != null) {
                        if (canRetry && !contentObserved) {
                            signatureError.toException(converted.thinkingSources, e)?.let { throw it }
                        }
                        false
                    } else {
                        val outcome = switchKeyOnFailure(e, triedKeys)
                        if (outcome != null && canRetry) {
                            send(AIStreamChunk.KeySwitched(outcome.newIndex, outcome.total))
                            true
                        } else false
                    }
                },
                attemptOnce = { onContent ->
                    val endpoint = baseUrl
                    val key = apiKey
                    attemptBaseUrl = endpoint
                    if (endpoint != requestBaseUrl) {
                        request = buildRequest(endpoint)
                        requestBaseUrl = endpoint
                    }
                    val observeContent = {
                        contentObserved = true
                        onContent()
                    }
                    withFirstContentTimeout(firstByteTimeoutMs) { firstContent ->
            val textBuilder = StringBuilder()
            val budget = StreamBudget()
            // content block index -> 累积中的 tool_use（仅 tool_use 块建条目，保序）。
            val toolBlocks = LinkedHashMap<Int, ToolBlockAcc>()
            val argumentPreviews = ToolArgumentsPreview()
            var stopReason: String? = null
            var stopDetail: String? = null
            var streamInputTokens = 0
            var streamOutputTokens = 0
            var streamCachedInputTokens = 0
            var streamCacheCreationTokens = 0
            // thinking block 的加密签名（signature_delta 事件携带），随 Final 上抛供工具循环回传。
            var signature: String? = null
            // content block index -> thinking / redacted_thinking 累积；按 index 分槽，避免一轮多个思考块被合并。
            val thinkingBlocks = LinkedHashMap<Int, ThinkingBlockAcc>()

            val body = firstContent.awaitBody(api.streamMessage(url = resolveApiUrl(endpoint), apiKey = key, extraHeaders = extraHeaders(key), request = request))

            body.use { rb ->
                firstContent.attach { rb.close() }
                val idleWatchdog = launchStreamIdleWatchdog(streamIdleTimeoutMs) { firstContent.closeBody() }
                val closeHandle = coroutineContext[Job]?.invokeOnCompletion {
                    runCatching { rb.close() }
                }
                try {
                    val reader = rb.charStream().buffered()
                    // 收到服务端 message_stop 事件即 break 正常结束；readLine() 返回 null 则视为
                    // 流被异常截断（网络中断/TCP 重置/readTimeout）必须抛异常；只有尚未收到内容时才会重试。
                    // 否则原本会用截断数据「正常完成」，表现为 AI 突然中断且无任何错误日志。
                    // （收到 message_stop 即 break，故走到 readLine()==null 时必然未收到过结束标记。）
                    while (true) {
                        coroutineContext.ensureActive()
                        val line = idleWatchdog.read { reader.readLine() }
                            ?: throw UnexpectedStreamEndException("Anthropic stream ended without message_stop")
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data.isEmpty()) continue
                        sseLog.append(line)
                        val obj = runCatching { JsonParser.parseString(data).asJsonObject }.getOrNull() ?: continue
                        // 单行 SSE 解析：不同上游/模型的字段类型偶有出入，Gson 的 getAsJsonObject/getAsJsonArray
                        // 在类型不符时会直接抛 ClassCastException，asString/asInt 对非原始值抛 UnsupportedOperationException。
                        // 单行异常不应中断整条流——宽松解析，出错仅跳过该行；必须放行 CancellationException。
                        try {
                            when (obj.get("type")?.asString) {
                                "error" -> {
                                    val errObj = obj.getAsJsonObject("error")
                                    val code = errObj?.get("type")?.takeIf { !it.isJsonNull }?.asString
                                    val msg = errObj?.get("message")?.takeIf { !it.isJsonNull }?.asString ?: "未知错误"
                                    throw StreamApiException(code, msg)
                                }
                                "message_start" -> {
                                    val usage = obj.get("message")?.takeIf { it.isJsonObject }?.asJsonObject
                                        ?.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject
                                    streamInputTokens = usage?.get("input_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                    // 缓存命中/写入数在 message_start 的 usage 里返回；部分上游会在 message_delta 补全，见该分支的覆盖逻辑。
                                    streamCachedInputTokens = usage?.get("cache_read_input_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                    streamCacheCreationTokens = usage?.get("cache_creation_input_tokens")?.takeIf { !it.isJsonNull }?.asInt ?: 0
                                }
                                "content_block_start" -> {
                                    val index = obj.get("index")?.asInt ?: continue
                                    val block = obj.getAsJsonObject("content_block")
                                    when (block?.get("type")?.asString) {
                                        "tool_use" -> {
                                            coroutineContext[StreamOutputFence]?.block()
                                            firstContent.receivedContent()
                                            observeContent()
                                            val name = block.get("name")?.asString ?: ""
                                            toolBlocks[index] = ToolBlockAcc(
                                                id = block.get("id")?.asString ?: "",
                                                name = name,
                                                initialArgs = block.get("input")?.takeIf { it.isJsonObject }?.toString().orEmpty().also { budget.add(it) }
                                            )
                                            // 工具名先于参数到达：立刻告诉 UI「模型准备调什么」，
                                            // 免得参数流式期间一直停在「正在思考」
                                            if (name.isNotEmpty()) send(AIStreamChunk.ToolCallDeclared(name))
                                            toolBlocks[index]?.let { acc ->
                                                argumentPreviews.update(acc.id, acc.name, acc.initialArgs)?.let { send(it) }
                                            }
                                        }
                                        "thinking" -> thinkingBlocks[index] = ThinkingBlockAcc(type = "thinking").also { acc ->
                                            val initial = block.get("thinking")?.takeIf { !it.isJsonNull }?.asString ?: ""
                                            budget.add(initial)
                                            acc.thinking.append(initial)
                                            if (initial.isNotEmpty()) {
                                                firstContent.receivedContent()
                                                observeContent()
                                            }
                                            acc.signature = block.get("signature")?.takeIf { !it.isJsonNull }?.asString
                                        }
                                        // redacted_thinking 的 data 在 start 事件一次性给全，没有对应 delta。
                                        "redacted_thinking" -> thinkingBlocks[index] = ThinkingBlockAcc(type = "redacted_thinking").also { acc ->
                                            acc.data = block.get("data")?.takeIf { !it.isJsonNull }?.asString
                                            if (!acc.data.isNullOrEmpty()) {
                                                firstContent.receivedContent()
                                                observeContent()
                                            }
                                        }
                                    }
                                }
                                "content_block_delta" -> {
                                    val delta = obj.getAsJsonObject("delta") ?: continue
                                    when (delta.get("type")?.asString) {
                                        "text_delta" -> {
                                            val t = delta.get("text")?.asString ?: ""
                                            if (t.isNotEmpty()) {
                                                budget.add(t)
                                                textBuilder.append(t)
                                                firstContent.receivedContent()
                                                observeContent()
                                                send(AIStreamChunk.TextDelta(t))
                                            }
                                        }
                                        "thinking_delta" -> {
                                            val t = delta.get("thinking")?.asString ?: ""
                                            if (t.isNotEmpty()) {
                                                budget.add(t)
                                                obj.get("index")?.asInt?.let { idx ->
                                                    thinkingBlocks.getOrPut(idx) { ThinkingBlockAcc(type = "thinking") }
                                                        .thinking.append(t)
                                                }
                                                // 思考内容不落库，但收到后当前流不再自动重放；同时取消首字节超时。
                                                firstContent.receivedContent()
                                                observeContent()
                                                send(AIStreamChunk.ReasoningDelta(t))
                                            }
                                        }
                                        "signature_delta" -> {
                                            val sig = delta.get("signature")?.asString ?: ""
                                            if (sig.isNotEmpty()) {
                                                signature = sig
                                                obj.get("index")?.asInt?.let { idx ->
                                                    thinkingBlocks.getOrPut(idx) { ThinkingBlockAcc(type = "thinking") }
                                                        .signature = sig
                                                }
                                            }
                                        }
                                        "input_json_delta" -> {
                                            coroutineContext[StreamOutputFence]?.block()
                                            val index = obj.get("index")?.asInt
                                            val partial = delta.get("partial_json")?.asString ?: ""
                                            budget.add(partial)
                                            if (index != null) toolBlocks[index]?.let { acc ->
                                                acc.args.append(partial)
                                                argumentPreviews.update(acc.id, acc.name, acc.args)?.let { send(it) }
                                            }
                                        }
                                    }
                                }
                                "message_stop" -> break
                                "message_delta" -> {
                                    val delta = obj.get("delta")?.takeIf { it.isJsonObject }?.asJsonObject
                                    delta?.get("stop_reason")?.takeIf { !it.isJsonNull }?.asString?.let {
                                        stopReason = it
                                    }
                                    delta?.get("stop_details")?.takeIf { it.isJsonObject }?.asJsonObject
                                        ?.get("explanation")?.takeIf { !it.isJsonNull }?.asString?.let {
                                            stopDetail = it
                                        }
                                    val usage = obj.get("usage")?.takeIf { it.isJsonObject }?.asJsonObject
                                    // 官方协议 message_delta 的 usage 只有 output_tokens，但部分上游（如 New API 中转）
                                    // 会在此携带完整 usage，且这里的 input_tokens 才是终态值、与 message_start 可能不同，
                                    // 故存在即覆盖，避免总输入少算未缓存的那部分。
                                    usage?.get("input_tokens")?.takeIf { !it.isJsonNull }?.asInt?.let {
                                        streamInputTokens = it
                                    }
                                    usage?.get("output_tokens")?.takeIf { !it.isJsonNull }?.asInt?.let {
                                        streamOutputTokens = it
                                    }
                                    usage?.get("cache_read_input_tokens")?.takeIf { !it.isJsonNull }?.asInt?.let {
                                        streamCachedInputTokens = it
                                    }
                                    usage?.get("cache_creation_input_tokens")?.takeIf { !it.isJsonNull }?.asInt?.let {
                                        streamCacheCreationTokens = it
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: StreamApiException) {
                            throw e
                        } catch (e: Exception) {
                            coroutineContext.ensureActive()
                            // 该行 SSE 解析失败，跳过；不影响已累积文本与后续行。
                        }
                    }
                } finally {
                    idleWatchdog.cancel()
                    closeHandle?.dispose()
                }
            }

            val requestDurationMillis = firstContent.requestDurationMillis()
            toolBlocks.values.forEach { acc ->
                argumentPreviews.update(acc.id, acc.name, acc.argumentText(), force = true)?.let { send(it) }
            }
            val toolCalls = toolBlocks.values.map { acc ->
                ToolCall(id = acc.id, name = acc.name, arguments = parseArgs(acc.argumentText().toString()))
            }
            send(AIStreamChunk.Final(AIResponse(content = textBuilder.toString(), toolCalls = toolCalls, stopReason = stopReason, stopDetail = stopDetail, signature = signature, thinkingBlocksJson = encodeThinkingBlocks(thinkingBlocks.values.map { it.toBlock() }), inputTokens = totalInputTokens(streamInputTokens, streamCachedInputTokens, streamCacheCreationTokens), outputTokens = streamOutputTokens, cachedInputTokens = streamCachedInputTokens, cacheCreationTokens = streamCacheCreationTokens), requestDurationMillis, firstContent.firstContentLatencyMillis()))
                    }
                },
                onRetry = { attempt, max, error -> send(AIStreamChunk.Retrying(attempt, max, error)) }
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            val enriched = e.enrichWithHttpErrorBody()
            AILogger.logError(logSessionId, "Anthropic", enriched, seq)
            // 400 文案常带白名单：学到之后后续请求直接用，不再重复踩同一个档位。
            observeReasoningError(enriched, attemptBaseUrl)
            throw enriched
        } finally {
            // 无论成功/失败/取消，把已收到的原始 SSE 落盘（重试时会从上次中断处续写）。
            sseLog.finish()
        }
    }.flowOn(Dispatchers.IO)

    /** 流式过程中按 content block index 累积的 tool_use 状态。 */
    private class ToolBlockAcc(val id: String, val name: String, val initialArgs: String) {
        val args = StringBuilder()

        fun argumentText(): CharSequence = if (args.isNotEmpty()) args else initialArgs
    }

    /** 流式过程中按 content block index 累积的 thinking / redacted_thinking 状态。 */
    private class ThinkingBlockAcc(val type: String) {
        val thinking = StringBuilder()
        var signature: String? = null
        var data: String? = null

        fun toBlock(): AnthropicContentBlock = AnthropicContentBlock(
            type = type,
            thinking = if (type == "thinking") thinking.toString() else null,
            signature = signature,
            data = data
        )
    }

    internal class OutputBudgetExceededException(val availableTokens: Int, val requiredTokens: Long) :
        IllegalStateException("Output token budget insufficient: available=$availableTokens, required=$requiredTokens")

    /** 预算型思考也占用 max_tokens；预检和实际发包须为正文预留相同的空间。 */
    internal fun minimumOutputTokens(thinkingBudget: Int?): Long =
        thinkingBudget?.toLong()?.plus(MIN_CONTENT_TOKENS) ?: 1L

    /** 没有显式请求上限时保留原有行为，允许为思考预算补足正文空间。 */
    private fun resolveMaxTokens(thinking: AnthropicThinkingConfig?, requestOutputTokenLimit: Int?): Int {
        val limit = maxOutputTokens?.takeIf { it > 0 } ?: DEFAULT_MAX_TOKENS
        val budget = thinking?.budget_tokens
        if (requestOutputTokenLimit != null) {
            val cappedLimit = minOf(limit, requestOutputTokenLimit)
            val required = minimumOutputTokens(budget)
            if (cappedLimit < required) throw OutputBudgetExceededException(cappedLimit, required)
            return cappedLimit
        }
        return if (budget == null) limit else maxOf(limit, budget + MIN_CONTENT_TOKENS)
    }

    /** thinking / redacted_thinking 块原样序列化为快照；无块时 null。 */
    private fun encodeThinkingBlocks(blocks: List<AnthropicContentBlock>): String? =
        blocks.takeIf { it.isNotEmpty() }?.let { gson.toJson(it) }

    /** 反序列化 [encodeThinkingBlocks] 的快照；损坏或为空时返回空列表，由调用方回退旧逻辑。 */
    private fun decodeThinkingBlocks(json: String): List<AnthropicContentBlock> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            gson.fromJson(json, Array<AnthropicContentBlock>::class.java)?.toList().orEmpty()
        }.getOrDefault(emptyList())
    }

    /**
     * 思考强度 → Anthropic thinking 配置，档位与关闭语义由 [ReasoningResolver] 判定：
     * - 4.6+/5 系（adaptive）：档位直传 `output_config.effort`，thinking 用 adaptive+summarized；
     * - ≤4.5（仅 budget_tokens）：档位换算成思考预算（见 [ReasoningResolver] 的 ANTHROPIC_BUDGETS）；
     * - 关闭思考：`thinking.type=disabled`；模型思考恒开时不发关闭（而是已由 resolver 降为最低档），
     *   Sonnet 5.5 的关闭语义是 `between_tools`。
     */
    private fun buildThinkingConfig(reasoningEffort: String?, endpoint: String): Pair<AnthropicThinkingConfig?, AnthropicOutputConfig?> {
        val plan = ReasoningResolver.plan(ReasoningProtocol.ANTHROPIC, model, reasoningEffort, effectiveReasoningCapability(endpoint))
        return when (val wire = plan.wire) {
            is ReasoningWire.Effort -> AnthropicThinkingConfig(
                type = "adaptive",
                display = "summarized"
            ) to AnthropicOutputConfig(effort = wire.value)

            is ReasoningWire.Budget -> AnthropicThinkingConfig(
                type = "enabled",
                budget_tokens = wire.tokens
            ) to null

            is ReasoningWire.DisableToggle,
            ReasoningWire.DisableEffortNone -> AnthropicThinkingConfig(type = "disabled") to
                plan.extraEffort?.let { AnthropicOutputConfig(effort = it) }

            ReasoningWire.BetweenTools -> AnthropicThinkingConfig(type = "between_tools") to
                plan.extraEffort?.let { AnthropicOutputConfig(effort = it) }

            ReasoningWire.Omit -> null to null
        }
    }

    /** 把累积的工具入参 JSON 字符串解析为 JsonObject；为空或非法时回退为空对象。 */
    private fun parseArgs(raw: String): JsonObject {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return JsonObject(emptyMap())
        return runCatching { Json.parseToJsonElement(trimmed).jsonObject }.getOrElse { JsonObject(emptyMap()) }
    }

    private data class ConvertedMessages(
        val messages: List<AnthropicMessage>,
        val thinkingSources: Map<Int, ThinkingMessageSource>
    )

    private fun convertToAnthropicMessages(messages: List<AgentMessage>, addMessageBreakpoint: Boolean): ConvertedMessages {
        val result = mutableListOf<AnthropicMessage>()
        val thinkingSources = linkedMapOf<Int, ThinkingMessageSource>()
        // 防御性跟踪：上一个 assistant 消息是否包含 tool_use
        var lastAssistantHadToolUse = false
        var lastUserIndex: Int? = null

        for (message in messages) {
            when (message) {
                is AgentMessage.UserMessage -> {
                    result.add(AnthropicMessage(role = "user", content = message.toAnthropicUserContent()))
                    lastUserIndex = result.lastIndex
                    lastAssistantHadToolUse = false
                }
                is AgentMessage.AssistantMessage -> {
                    val contentBlocks = mutableListOf<AnthropicContentBlock>()
                    // 工具循环/多轮时须把上轮 thinking / redacted_thinking 块原样、原序回传，否则 400。
                    // 优先用原生快照（唯一能满足「不得修改」的形式）；旧数据/备份恢复只有 signature 时退回单块。
                    val snapshot = decodeThinkingBlocks(message.thinkingBlocksJson)
                    if (snapshot.isNotEmpty()) {
                        contentBlocks.addAll(snapshot)
                    } else if (message.signature.isNotEmpty()) {
                        contentBlocks.add(
                            AnthropicContentBlock(
                                type = "thinking",
                                thinking = message.reasoning,
                                signature = message.signature
                            )
                        )
                    }
                    if (message.content.isNotEmpty()) {
                        contentBlocks.add(AnthropicContentBlock(type = "text", text = message.content))
                    }

                    for (toolCall in message.toolCalls) {
                         @Suppress("UNCHECKED_CAST")
                         val inputMap = jsonElementToMap(JsonObject(toolCall.arguments)) as Map<String, Any>

                         contentBlocks.add(
                            AnthropicContentBlock(
                                type = "tool_use",
                                id = toolCall.id,
                                name = toolCall.name,
                                input = inputMap
                            )
                        )
                    }

                    lastAssistantHadToolUse = message.toolCalls.isNotEmpty()

                    if (contentBlocks.isNotEmpty()) {
                        result.add(AnthropicMessage(role = "assistant", content = contentBlocks))
                        val thinkingIndices = contentBlocks.indices.filter {
                            contentBlocks[it].type == "thinking" || contentBlocks[it].type == "redacted_thinking"
                        }.toSet()
                        if (thinkingIndices.isNotEmpty()) {
                            thinkingSources[result.lastIndex] = ThinkingMessageSource(
                                messageId = message.id,
                                thinkingBlockIndices = thinkingIndices,
                                hasSignedThinking = contentBlocks.any {
                                    (it.type == "thinking" && !it.signature.isNullOrEmpty()) ||
                                        (it.type == "redacted_thinking" && !it.data.isNullOrEmpty())
                                }
                            )
                        }
                    }
                }
                is AgentMessage.ToolResultMessage -> {
                    // 防御性清理：跳过没有配对 tool_use 的孤立 tool_result
                    if (!lastAssistantHadToolUse) continue
                    // 文件类工具喂模型用精简投影文本（减少完整 diff 回传的 token），UI/持久化仍走完整 result。
                    val modelText = message.modelResult
                        ?: modelToolResultText(message.toolName, message.result)
                        ?: message.result
                    val content: Any = if (message.images.isNotEmpty()) {
                        val contentList = mutableListOf<AnthropicContentBlock>()
                        if (modelText.isNotBlank()) {
                            contentList.add(AnthropicContentBlock(type = "text", text = modelText))
                        }
                        message.images.forEach { img ->
                            contentList.add(img.toAnthropicImageBlock())
                        }
                        contentList
                    } else {
                        modelText
                    }
                    val resultBlock = AnthropicContentBlock(
                        type = "tool_result",
                        tool_use_id = message.id,
                        content = content
                    )
                    // 同一条 assistant 里的多个 tool_use，其 tool_result 必须全部放进紧随的那一条 user 消息：
                    // 官方端会把连续的 user 消息合并成一轮，但部分兼容网关不合并，会直接报
                    // "`tool_use` ids were found without `tool_result` blocks immediately after"。
                    val previous = result.lastOrNull()
                    val previousBlocks = (previous?.content as? List<*>)?.filterIsInstance<AnthropicContentBlock>()
                    if (
                        previous?.role == "user" &&
                        !previousBlocks.isNullOrEmpty() &&
                        previousBlocks.all { it.type == "tool_result" }
                    ) {
                        result[result.lastIndex] = previous.copy(content = previousBlocks + resultBlock)
                    } else {
                        result.add(AnthropicMessage(role = "user", content = listOf(resultBlock)))
                    }
                    lastUserIndex = result.lastIndex
                }
            }
        }

        if (addMessageBreakpoint) {
            val idx = lastUserIndex
            if (idx != null) {
                val msg = result[idx]
                val newContent = when (val c = msg.content) {
                    is String -> if (c.isNotBlank()) {
                        listOf(AnthropicContentBlock(type = "text", text = c, cache_control = CACHE_BREAKPOINT))
                    } else c
                    is List<*> -> {
                        val blocks = c.map { it as AnthropicContentBlock }
                        val lastText = blocks.indexOfLast { it.type == "text" && !it.text.isNullOrBlank() }
                        val breakpoint = if (lastText >= 0) lastText else blocks.indexOfLast {
                            when (it.type) {
                                "tool_result" -> !it.tool_use_id.isNullOrBlank() && it.content != null
                                "image" -> !it.source.isNullOrEmpty()
                                "tool_use" -> !it.id.isNullOrBlank() && !it.name.isNullOrBlank() && it.input != null
                                else -> false
                            }
                        }
                        blocks.mapIndexed { i, b ->
                            if (i == breakpoint) b.copy(cache_control = CACHE_BREAKPOINT) else b
                        }
                    }
                    else -> c
                }
                result[idx] = msg.copy(content = newContent)
            }
        }

        return ConvertedMessages(result, thinkingSources)
    }

    /** 显式缓存断点值：Anthropic ephemeral prompt caching。 */
    private fun buildSystemPayload(systemPrompt: String): Any? {
        if (systemPrompt.isBlank()) return null
        if (!cacheBreakpointsEnabled) return systemPrompt
        return listOf(
            mapOf(
                "type" to "text",
                "text" to systemPrompt,
                "cache_control" to CACHE_BREAKPOINT
            )
        )
    }

    /** Convert a Map<String, Any> (from Gson) to a JsonObject */
    private fun mapToJson(map: Map<String, Any>): JsonObject {
        val mutable = mutableMapOf<String, kotlinx.serialization.json.JsonElement>()
        for ((k, v) in map) {
            mutable[k] = when (v) {
                is String -> JsonPrimitive(v)
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                is Map<*, *> -> {
                    @Suppress("UNCHECKED_CAST")
                    mapToJson(v as Map<String, Any>)
                }
                else -> JsonPrimitive(v.toString())
            }
        }
        return JsonObject(mutable)
    }

    /** Convert a JsonObject back to Map<String, Any> for Anthropic API */
    private fun jsonElementToMap(element: kotlinx.serialization.json.JsonElement): Any {
        return when (element) {
            is JsonObject -> element.mapValues { (_, v) -> jsonElementToMap(v) }
            is kotlinx.serialization.json.JsonArray -> element.map { jsonElementToMap(it) }
            is JsonPrimitive -> element.contentOrNull ?: ""
        }
    }

    private fun AgentMessage.UserMessage.toAnthropicUserContent(): Any {
        if (images.isEmpty()) return content

        val blocks = mutableListOf<AnthropicContentBlock>()
        if (content.isNotBlank()) {
            blocks.add(AnthropicContentBlock(type = "text", text = content))
        }
        images.forEach { image ->
            blocks.add(image.toAnthropicImageBlock())
        }
        return blocks
    }

    private fun AgentImage.toAnthropicImageBlock(): AnthropicContentBlock {
        return AnthropicContentBlock(
            type = "image",
            source = mapOf(
                "type" to "base64",
                "media_type" to mimeType,
                "data" to base64Data
            )
        )
    }

    private companion object {
        /** 显式缓存断点：Anthropic ephemeral prompt caching。 */
        val CACHE_BREAKPOINT = mapOf("type" to "ephemeral")

        /**
         * Anthropic 的 `input_tokens` 只算未命中缓存的部分，总输入还要加上 cache_read / cache_creation——
         * 与 OpenAI（`prompt_tokens` 含 `cached_tokens`）、Gemini（`promptTokenCount`）口径对齐。
         * 上下文占用、压缩触发、费用与缓存命中率都按总输入算。
         */
        fun totalInputTokens(input: Int, cacheRead: Int?, cacheCreation: Int?): Int =
            input + (cacheRead ?: 0) + (cacheCreation ?: 0)

        /** 模型元数据缺输出上限时的兜底最大输出 token。 */
        const val DEFAULT_MAX_TOKENS = 16384

        /** 开启 thinking 时为正文预留的最小 token 数（max_tokens 必须大于思考预算）。 */
        const val MIN_CONTENT_TOKENS = 4096

        val gson = com.google.gson.Gson()
    }
}
