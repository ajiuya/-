package com.aicode.feature.agent.domain.tool.container

import android.content.Context
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeAuthorizationRequired
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwner
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.StreamingAgentTool
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.ToolStreamEvent
import com.aicode.feature.terminal.domain.TerminalSessionProvider
import com.aicode.feature.terminal.domain.TabInfo
import com.aicode.feature.terminal.domain.TerminalTaskRecord
import com.aicode.feature.terminal.domain.TerminalTaskScopeResolver
import com.aicode.feature.terminal.data.repository.TerminalTaskHistoryRepository
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/**
 * 取出 JSON 字符串参数的「真实内容」。
 *
 * 注意：不能用 `toString().removeSurrounding("\"")`：[toString] 返回 JSON 序列化形式（外层带引号、
 * 内部引号被转义成 `\"`），剥掉外层引号后内部仍是字面 `\"`，会把 `echo "*.vue"` 变成
 * `echo \"*.vue\"` 导致 shell 把引号当字面输出。必须用 [jsonPrimitive]/[contentOrNull] 取解码后内容。
 */
private fun JsonElement.asPlainString(): String? =
    (this as? JsonPrimitive)?.contentOrNull

/**
 * 解析标签 id 列表参数：接受 JSON 数组（`["term-1","term-2"]`），
 * 也兼容模型偶尔传的逗号/分号/空白分隔字符串（`"term-1, term-2"`）。
 */
internal fun parseTabIds(element: JsonElement?): List<String> {
    val raw = when (element) {
        is JsonArray -> element.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
        is JsonPrimitive -> element.contentOrNull?.split(',', ';', ' ', '\n', '\t').orEmpty()
        else -> emptyList()
    }
    return raw.map { it.trim() }.filter { it.isNotEmpty() }
}

/**
 * `read` 的 filter：按行保留匹配 [regex] 的行（[Regex.containsMatchIn]，即行内任意位置命中即可）。
 * 行分隔与 [String.lineSequence] 一致，兼容 `\n`、`\r\n`、`\r`。
 */
internal fun filterOutputLines(output: String, regex: Regex): List<String> =
    output.lineSequence().filter { regex.containsMatchIn(it) }.toList()

/**
 * 统一的后台终端会话工具：用一个 `action` 参数区分三种操作，把原先的
 * `run_background_command` / `send_terminal_input` / `read_terminal_output` 三个工具合一。
 *
 * - `start`：把长驻命令（如 `npm run dev`、服务进程）开在一个常驻后台终端标签里，立即返回 tab_id，
 *   不阻塞等待。命令进程持续运行，AI 之后凭返回的 id 用 send/read 继续。
 * - `send`：按 tab_id 向某个后台或交互终端发送一行命令/输入（默认自动回车执行），随后短暂捕获输出。
 * - `key`：按 tab_id 发送常见快捷键/控制字符（如 Ctrl-C、Ctrl-D、方向键）。
 * - `read`：按 tab_id 默认读取自上次交付结果后的新增输出，`full=true` 回看当前有界快照；
 *   省略 tab_id 则列出所有标签，`filter` 正则只筛选本次读取的输出。
 * - `close`：按 tab_id 关闭某个终端标签；也可用 `tab_ids` 数组一次关闭多个。
 *
 * 授权：start 动作按 shell 命令前缀匹配（见 [com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine]），
 * send 动作按输入内容匹配，key/read/close 按整工具匹配。
 */
class TerminalSessionTool @Inject constructor(
    private val sessionManager: TerminalSessionProvider,
    private val taskHistory: TerminalTaskHistoryRepository,
    private val historyScopeResolver: TerminalTaskScopeResolver,
    private val outputCursor: TerminalOutputCursor,
    @param:ApplicationContext private val appContext: Context
) : AgentTool(), StreamingAgentTool {
    private companion object {
        const val TAG = "TerminalSessionTool"

        /** start 启动后捕获初始输出的最长时间（毫秒）：命令若提前退出则立即返回，否则最多等满。 */
        const val START_CAPTURE_MS = 5_000L

        /** 轮询命令是否退出的间隔（毫秒）。 */
        const val START_POLL_INTERVAL_MS = 200L

        val SUPPORTED_KEYS = listOf(
            "ctrl+c",
            "ctrl+d",
            "ctrl+z",
            "ctrl+l",
            "ctrl+u",
            "ctrl+w",
            "esc",
            "tab",
            "enter",
            "up",
            "down",
            "left",
            "right"
        )
    }

    override val name = "terminal"
    override val description =
        "启动和管理当前执行环境（本地容器或远程 SSH）的持续终端会话，适合耗时任务（构建、安装依赖）、常驻服务或需要多次输入的交互命令。会自行结束且需等待结果的任务用 start + notify=true，常驻或交互式任务按需 read/send/key。start 返回当前有界输出快照，send/read 默认返回自上次交付结果后的增量；read full=true 回看当前已有的有界快照，不是无限历史。filter 正则只筛选本次读取的输出。中断前台进程用 key=ctrl+c。本地 notify=true 任务另有只读 history_id，始终读取完整存档后筛选，可核对已保存快照与真实退出码，未知结果不能视为完成。历史不能发送输入或重跑。close 可用 tab_ids 一次关闭多个标签。"
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        return when (actionOf(args)) {
            "read" -> setOf(ToolCapability.READ_WORKSPACE)
            else -> capabilities
        }
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作类型：start=启动后台命令；send=向终端发输入；key=发送快捷键；read=读终端输出（可用 filter 正则筛选）；close=关闭终端标签（可用 tab_ids 批量）",
            required = true,
            enum = listOf("start", "send", "key", "read", "close")
        ),
        "command" to ToolParameter(
            name = "command",
            type = ParameterType.STRING,
            description = "start 必填：在终端会话中启动的 Shell 命令，如构建命令或 npm run dev。",
            required = false
        ),
        "title" to ToolParameter(
            name = "title",
            type = ParameterType.STRING,
            description = "start 可选：标签显示名；不填则用 tab id",
            required = false
        ),
        "notify" to ToolParameter(
            name = "notify",
            type = ParameterType.BOOLEAN,
            description = "start 可选：耗时但会自行结束、且需要结果的任务设为 true，结束后通知 AI 并附退出码与末尾输出，无需轮询或 sleep 等待。start 只捕获约 5 秒初始输出。默认 false；常驻服务或交互式任务按需用 read 查看输出。",
            required = false
        ),
        "tab_id" to ToolParameter(
            name = "tab_id",
            type = ParameterType.STRING,
            description = "send/key/read/close 用：目标终端标签 id，如 'term-2'；read 省略则列出所有标签；close 可改用 tab_ids 批量关闭",
            required = false
        ),
        "tab_ids" to ToolParameter(
            name = "tab_ids",
            type = ParameterType.ARRAY,
            description = "close 可选：要关闭的终端标签 id 数组，可一次关闭多个，如 [\"term-1\",\"term-2\"]；与 tab_id 同时给时合并去重",
            required = false,
            itemsSchema = mapOf("type" to "string")
        ),
        "history_id" to ToolParameter(
            name = "history_id",
            type = ParameterType.STRING,
            description = "read 可选：本地后台任务的独立历史 ID，读取当前工作区及发起会话的只读快照；不能与 tab_id 同传，不能用于 send/key/close。结果未知时先核验，不自动重跑。",
            required = false
        ),
        "filter" to ToolParameter(
            name = "filter",
            type = ParameterType.STRING,
            description = "read 可选：按行筛选本次读取输出的正则表达式（Java 语法，区分大小写，可加 (?i) 忽略大小写）。默认筛选增量；无匹配时返回本次读取行数并消费已读范围，可用 full=true 回看当前有界快照。非法正则不读取或消费输出。history_id 筛选完整存档。",
            required = false
        ),
        "full" to ToolParameter(
            name = "full",
            type = ParameterType.BOOLEAN,
            description = "read 可选：默认 false，只返回自上次交付结果后的新增输出；true 返回并标记当前已有的有界终端快照，不是无限历史。history_id 始终读取完整只读存档。",
            required = false
        ),
        "input" to ToolParameter(
            name = "input",
            type = ParameterType.STRING,
            description = "send 必填：要发送的命令或文本",
            required = false
        ),
        "key" to ToolParameter(
            name = "key",
            type = ParameterType.STRING,
            description = "key 必填：要发送的快捷键/控制字符。常用：ctrl+c 中断前台进程，ctrl+d 发送 EOF，ctrl+z 挂起，esc/tab/enter/方向键用于交互程序",
            required = false,
            enum = SUPPORTED_KEYS
        ),
        "submit" to ToolParameter(
            name = "submit",
            type = ParameterType.BOOLEAN,
            description = "send 可选：是否在末尾追加回车以执行该命令，默认 true",
            required = false
        ),
        "elevate" to ToolParameter(
            name = "elevate",
            type = ParameterType.BOOLEAN,
            description = "start/send 的命令被安全防护拒绝且确需执行时，设为 true 重试，通过弹窗申请仅本次允许或本会话始终允许；会话授权只匹配相同完整命令，显式禁止规则仍优先生效。",
            required = false
        )
    )

    private fun actionOf(args: Map<String, JsonElement>): String =
        args["action"]?.asPlainString()?.trim()?.lowercase() ?: ""

    private fun callerOwner(sessionId: String?): RuntimeOwner? =
        sessionId?.let { runCatching { RuntimeOwner(RuntimeOwnerKind.AGENT, it) }.getOrNull() }

    private fun ownerRequired() = ToolResult.Error("Terminal session owner is required", "TERMINAL_OWNER_REQUIRED")

    private fun authorizationRequired() = ToolResult.Error(
        "CHROOT authorization is required for this session. Use the native instance authorization entry, then retry.",
        "LOCAL_RUNTIME_AUTHORIZATION_REQUIRED"
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission = when (actionOf(args)) {
        "start" -> {
            val command = args["command"]?.asPlainString() ?: "未知命令"
            val title = args["title"]?.asPlainString()
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = "确认启动后台命令",
                summary = command,
                details = "后台标签：${title?.takeIf { it.isNotBlank() } ?: "自动命名"}\n命令会持续运行，直到进程退出或手动停止。",
                argsPreview = argsPreview
            )
        }
        "send" -> {
            val tabId = args["tab_id"]?.asPlainString() ?: "未知标签"
            val input = args["input"]?.asPlainString() ?: "未知输入"
            val submit = args["submit"]?.asPlainString()?.toBooleanStrictOrNull() ?: true
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = "确认发送终端输入",
                summary = input,
                details = "目标终端：$tabId\n自动回车执行：${if (submit) "是" else "否"}",
                argsPreview = argsPreview
            )
        }
        "key" -> {
            val tabId = args["tab_id"]?.asPlainString() ?: "未知标签"
            val key = args["key"]?.asPlainString() ?: "未知快捷键"
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = "确认发送终端快捷键",
                summary = key,
                details = "目标终端：$tabId",
                argsPreview = argsPreview
            )
        }
        "close" -> {
            val ids = (parseTabIds(args["tab_ids"]) + parseTabIds(args["tab_id"])).distinct()
            val summary = ids.joinToString("、").ifBlank { "未知标签" }
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = if (ids.size > 1) "确认关闭 ${ids.size} 个终端标签" else "确认关闭终端标签",
                summary = summary,
                details = "将关闭终端 $summary，并终止其中仍在运行的进程。",
                argsPreview = argsPreview
            )
        }
        else -> {
            val tabId = args["tab_id"]?.asPlainString()
            val historyId = args["history_id"]?.asPlainString()
            PendingToolPermission(
                id = callId,
                toolName = name,
                title = "确认读取终端输出",
                summary = historyId?.takeIf { it.isNotBlank() } ?: tabId?.takeIf { it.isNotBlank() } ?: "列出所有标签",
                details = when {
                    !historyId.isNullOrBlank() -> "读取所属会话与当前本地工作区的只读任务历史 $historyId"
                    tabId.isNullOrBlank() -> "列出当前终端标签及所属任务历史"
                    else -> "读取终端 $tabId 的当前输出"
                },
                argsPreview = argsPreview
            )
        }
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult = execute(args, null)

    /** 非流式兜底路径也带上发起会话 id，与 [executeStream] 保持一致（后台命令通知能回投到源会话）。 */
    override suspend fun executeWithContext(
        args: Map<String, JsonElement>,
        context: com.aicode.feature.agent.domain.model.AgentContext
    ): ToolResult = execute(args, context.sessionId)

    private data class OutputAccess(
        val scope: TerminalOutputScope,
        val execution: WorkspaceExecutionContext?
    ) {
        fun checkCurrent() {
            if (WorkspaceExecutionContext.current() !== execution) {
                throw CancellationException("Terminal execution source changed")
            }
            execution?.checkCurrent()
        }
    }

    private data class PreparedResult(
        val result: ToolResult,
        val pending: TerminalOutputCursor.PendingRead? = null,
        val access: OutputAccess? = null
    )

    private fun outputAccess(owner: RuntimeOwner): OutputAccess {
        val execution = WorkspaceExecutionContext.current()
        return OutputAccess(
            TerminalOutputScope(owner, execution?.mode, execution?.fileCacheIdentity),
            execution
        ).also { it.checkCurrent() }
    }

    private suspend fun commit(prepared: PreparedResult) {
        currentCoroutineContext().ensureActive()
        prepared.access?.checkCurrent()
        if (prepared.result is ToolResult.Success) prepared.pending?.let(outputCursor::commit)
    }

    private suspend fun execute(args: Map<String, JsonElement>, sourceSessionId: String?): ToolResult {
        val prepared = prepareExecution(args, sourceSessionId)
        commit(prepared)
        return prepared.result
    }

    private suspend fun prepareExecution(
        args: Map<String, JsonElement>,
        sourceSessionId: String?,
        stream: FlowCollector<ToolStreamEvent>? = null
    ): PreparedResult {
        if (args.containsKey("history_id") && actionOf(args) != "read") {
            return PreparedResult(ToolResult.Error("history_id 只供读取，不能恢复或操作进程", "TERMINAL_HISTORY_READ_ONLY"))
        }
        val action = actionOf(args)
        val owner = callerOwner(sourceSessionId)
        if (action in setOf("start", "send", "key", "close") && owner == null) return PreparedResult(ownerRequired())
        if (action == "read" && !args.containsKey("history_id") && owner == null) return PreparedResult(ownerRequired())
        val access = if (owner != null && !args.containsKey("history_id") &&
            action in setOf("start", "send", "key", "read", "close")) outputAccess(owner) else null
        return when (action) {
            "start" -> if (stream == null) start(args, requireNotNull(owner), requireNotNull(access))
                else stream.streamStart(args, requireNotNull(owner), requireNotNull(access))
            "send" -> if (stream == null) send(args, requireNotNull(owner), requireNotNull(access))
                else stream.streamSend(args, requireNotNull(owner), requireNotNull(access))
            "key" -> PreparedResult(sendKey(args, requireNotNull(owner), requireNotNull(access)))
            "read" -> read(args, sourceSessionId, owner, access)
            "close" -> PreparedResult(close(args, requireNotNull(owner), requireNotNull(access)))
            else -> PreparedResult(ToolResult.Error("缺少或非法的 action 参数（应为 start/send/key/read/close）"))
        }
    }

    /**
     * 事件流路径下，让 start/send 像 Bash 一样把等待窗口内的新输出实时推给 UI。
     * 其它动作保持非流式语义，直接返回最终结果。
     */
    override fun executeStream(
        args: Map<String, JsonElement>,
        context: com.aicode.feature.agent.domain.model.AgentContext
    ): Flow<ToolStreamEvent> = flow {
        val prepared = prepareExecution(args, context.sessionId, this)
        currentCoroutineContext().ensureActive()
        prepared.access?.checkCurrent()
        emit(ToolStreamEvent.Completed(prepared.result))
        commit(prepared)
    }

    private suspend fun FlowCollector<ToolStreamEvent>.streamStart(
        args: Map<String, JsonElement>,
        owner: RuntimeOwner,
        access: OutputAccess
    ): PreparedResult {
        val command = args["command"]?.asPlainString()
            ?: return PreparedResult(ToolResult.Error("start 操作缺少必需参数：command"))
        val title = args["title"]?.asPlainString()
        val notify = args["notify"]?.asPlainString()?.toBooleanStrictOrNull() ?: false
        val tabId = try {
            withContext(Dispatchers.Main) {
                access.checkCurrent()
                sessionManager.startOwnedBackgroundCommand(command, title, notify, owner)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LocalRuntimeAuthorizationRequired) {
            return PreparedResult(authorizationRequired())
        } catch (e: Exception) {
            FileLogger.e(TAG, "启动后台命令失败: $command", e)
            return PreparedResult(ToolResult.Error("启动后台命令失败：${e.message}"))
        }

        FileLogger.i(TAG, "后台命令已启动 tab=$tabId(流式捕获): $command")
        captureOutputFor(tabId, owner, access, initialOutput = "")
        return withContext(Dispatchers.Main) { capturedResult(tabId, owner, access, actionLabel = "start", full = true) }
    }

    private suspend fun FlowCollector<ToolStreamEvent>.streamSend(
        args: Map<String, JsonElement>,
        owner: RuntimeOwner,
        access: OutputAccess
    ): PreparedResult {
        val tabId = args["tab_id"]?.asPlainString()
        if (tabId.isNullOrBlank()) return PreparedResult(ToolResult.Error("send 操作缺少必需参数：tab_id"))
        val input = args["input"]?.asPlainString()
            ?: return PreparedResult(ToolResult.Error("send 操作缺少必需参数：input"))
        val submit = args["submit"]?.asPlainString()?.toBooleanStrictOrNull() ?: true

        val before = withContext(Dispatchers.Main) {
            access.checkCurrent()
            sessionManager.getOwnedTabOutput(tabId, owner)
        } ?: return PreparedResult(ToolResult.Error("未找到终端标签：$tabId"))

        val ok = withContext(Dispatchers.Main) {
            access.checkCurrent()
            sessionManager.sendOwnedInput(tabId, owner, input, appendNewline = submit)
        }
        if (!ok) {
            withContext(Dispatchers.Main) { clearIfMissing(access, tabId, owner) }
            return PreparedResult(ToolResult.Error("未找到终端标签：$tabId"))
        }
        FileLogger.i(TAG, "向 $tabId 发送输入(流式捕获): $input")

        captureOutputFor(tabId, owner, access, initialOutput = before)
        return withContext(Dispatchers.Main) { capturedResult(tabId, owner, access, actionLabel = "send") }
    }

    private suspend fun FlowCollector<ToolStreamEvent>.captureOutputFor(
        tabId: String,
        owner: RuntimeOwner,
        access: OutputAccess,
        initialOutput: String
    ) {
        var elapsed = 0L
        var lastOutput = initialOutput
        while (elapsed < START_CAPTURE_MS) {
            delay(START_POLL_INTERVAL_MS)
            elapsed += START_POLL_INTERVAL_MS

            val output = withContext(Dispatchers.Main) {
                access.checkCurrent()
                sessionManager.getOwnedTabOutput(tabId, owner)
            } ?: break
            access.checkCurrent()
            val delta = outputDelta(lastOutput, output)
            if (delta.isNotEmpty()) {
                emit(ToolStreamEvent.Progress(delta))
                lastOutput = output
            }
        }
    }

    /**
     * 启动后台命令标签，并捕获最多 [START_CAPTURE_MS] 毫秒内的初始输出后返回。
     *
     * 不像普通 start 那样只返回 tab_id 就结束——那样 AI 还得再调一次 read 才知道命令有没有立刻报错
     * （如命令不存在、端口被占）。这里启动后轮询：命令提前退出则立即返回（早失败早看见），否则等满
     * [START_CAPTURE_MS] 抓一段初始输出（dev server 的启动横幅、首次报错等通常都在这几秒内）。
     * 返回对象含 tab_id / 是否仍在运行 / 捕获到的输出，AI 据此判断要不要继续 send/read。
     *
     * TerminalSessionManager 内部需主线程，故整段切到 Main。
     */
    private suspend fun start(args: Map<String, JsonElement>, owner: RuntimeOwner, access: OutputAccess): PreparedResult = withContext(Dispatchers.Main) {
        access.checkCurrent()
        val command = args["command"]?.asPlainString()
            ?: return@withContext PreparedResult(ToolResult.Error("start 操作缺少必需参数：command"))
        val title = args["title"]?.asPlainString()
        val notify = args["notify"]?.asPlainString()?.toBooleanStrictOrNull() ?: false
        try {
            val tabId = sessionManager.startOwnedBackgroundCommand(command, title, notify, owner)
            FileLogger.i(TAG, "后台命令已启动 tab=$tabId: $command")

            // 轮询捕获初始输出：命令退出则提前结束，否则最多等满 START_CAPTURE_MS。
            var elapsed = 0L
            while (elapsed < START_CAPTURE_MS) {
                delay(START_POLL_INTERVAL_MS)
                elapsed += START_POLL_INTERVAL_MS
                access.checkCurrent()
                val running = sessionManager.listOwnedTabs(owner).firstOrNull { it.id == tabId }?.running ?: false
                if (!running) break
            }

            capturedResult(tabId, owner, access, actionLabel = "start", full = true)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LocalRuntimeAuthorizationRequired) {
            PreparedResult(authorizationRequired())
        } catch (e: Exception) {
            FileLogger.e(TAG, "启动后台命令失败: $command", e)
            PreparedResult(ToolResult.Error("启动后台命令失败：${e.message}"))
        }
    }

    /**
     * 向指定终端发送一行输入，默认回车执行，并等待一小段时间捕获输出。
     *
     * 与 start 保持一致：返回 tab_id / running / output，避免 AI 发送命令后必须再手动 read 一次
     * 才能看到即时结果。交互 shell 没有可靠的“命令结束”信号，因此这里固定等待 [START_CAPTURE_MS]。
     */
    private suspend fun send(args: Map<String, JsonElement>, owner: RuntimeOwner, access: OutputAccess): PreparedResult = withContext(Dispatchers.Main) {
        access.checkCurrent()
        val tabId = args["tab_id"]?.asPlainString()
            ?: return@withContext PreparedResult(ToolResult.Error("send 操作缺少必需参数：tab_id"))
        val input = args["input"]?.asPlainString()
            ?: return@withContext PreparedResult(ToolResult.Error("send 操作缺少必需参数：input"))
        val submit = args["submit"]?.asPlainString()?.toBooleanStrictOrNull() ?: true
        val ok = sessionManager.sendOwnedInput(tabId, owner, input, appendNewline = submit)
        if (ok) {
            FileLogger.i(TAG, "向 $tabId 发送输入: $input")
            var elapsed = 0L
            while (elapsed < START_CAPTURE_MS) {
                delay(START_POLL_INTERVAL_MS)
                elapsed += START_POLL_INTERVAL_MS
            }
            capturedResult(tabId, owner, access, actionLabel = "send")
        } else {
            val exists = sessionManager.listOwnedTabs(owner).any { it.id == tabId }
            if (exists) {
                PreparedResult(ToolResult.Error("终端 $tabId 已结束，无法发送命令，如需执行新命令请用 start 新建终端", "TERMINAL_NOT_ACTIVE"))
            } else {
                access.checkCurrent()
                outputCursor.clear(access.scope, tabId)
                PreparedResult(ToolResult.Error("未找到终端标签：$tabId", "TERMINAL_NOT_FOUND"))
            }
        }
    }

    /** 向指定终端发送预定义快捷键/控制字符。TerminalSessionManager 需主线程。 */
    private suspend fun sendKey(args: Map<String, JsonElement>, owner: RuntimeOwner, access: OutputAccess): ToolResult = withContext(Dispatchers.Main) {
        access.checkCurrent()
        val tabId = args["tab_id"]?.asPlainString()
            ?: return@withContext ToolResult.Error("key 操作缺少必需参数：tab_id")
        val key = args["key"]?.asPlainString()
            ?: return@withContext ToolResult.Error("key 操作缺少必需参数：key")
        val normalized = normalizeKey(key)
        val ok = when (normalized) {
            "ctrl+c" -> sessionManager.writeOwnedBytes(tabId, owner, 0x03)
            "ctrl+d" -> sessionManager.writeOwnedBytes(tabId, owner, 0x04)
            "ctrl+z" -> sessionManager.writeOwnedBytes(tabId, owner, 0x1A)
            "ctrl+l" -> sessionManager.writeOwnedBytes(tabId, owner, 0x0C)
            "ctrl+u" -> sessionManager.writeOwnedBytes(tabId, owner, 0x15)
            "ctrl+w" -> sessionManager.writeOwnedBytes(tabId, owner, 0x17)
            "esc", "escape" -> sessionManager.writeOwnedBytes(tabId, owner, 0x1B)
            "tab" -> sessionManager.writeOwnedBytes(tabId, owner, 0x09)
            "enter", "return" -> sessionManager.writeOwnedBytes(tabId, owner, 0x0D)
            "up" -> sessionManager.writeOwnedText(tabId, owner, "\u001B[A")
            "down" -> sessionManager.writeOwnedText(tabId, owner, "\u001B[B")
            "right" -> sessionManager.writeOwnedText(tabId, owner, "\u001B[C")
            "left" -> sessionManager.writeOwnedText(tabId, owner, "\u001B[D")
            else -> return@withContext ToolResult.Error("不支持的快捷键：$key，支持：${SUPPORTED_KEYS.joinToString(", ")}")
        }
        if (ok) {
            FileLogger.i(TAG, "向 $tabId 发送快捷键: $normalized")
            ToolResult.Success(JsonPrimitive("已向终端标签 $tabId 发送快捷键 $normalized，可用 terminal(action=\"read\", tab_id=\"$tabId\") 查看结果。"))
        } else {
            val exists = sessionManager.listOwnedTabs(owner).any { it.id == tabId }
            if (exists) {
                ToolResult.Error("终端 $tabId 已结束，无法发送快捷键", "TERMINAL_NOT_ACTIVE")
            } else {
                ToolResult.Error("未找到终端标签：$tabId", "TERMINAL_NOT_FOUND")
            }
        }
    }

    /** 读取终端输出；省略 tab_id 则列出所有标签。TerminalSessionManager 需主线程。 */
    private suspend fun read(
        args: Map<String, JsonElement>,
        sourceSessionId: String?,
        caller: RuntimeOwner?,
        access: OutputAccess?
    ): PreparedResult = withContext(Dispatchers.Main) {
        val tabId = args["tab_id"]?.asPlainString()?.takeIf { it.isNotBlank() }
        val historyId = args["history_id"]?.asPlainString()?.takeIf { it.isNotBlank() }
        if (args.containsKey("history_id") && historyId == null) {
            return@withContext PreparedResult(ToolResult.Error("history_id 不能为空", "INVALID_HISTORY_ID"))
        }
        if (tabId != null && historyId != null) {
            return@withContext PreparedResult(ToolResult.Error("tab_id 与 history_id 不能同时使用", "AMBIGUOUS_TERMINAL_TARGET"))
        }
        val filter = args["filter"]?.asPlainString()?.trim()?.takeIf { it.isNotEmpty() }
        val regex = try {
            filter?.let(::Regex)
        } catch (e: Exception) {
            return@withContext PreparedResult(ToolResult.Error("filter 不是合法的正则表达式：${e.message ?: filter}", "INVALID_REGEX"))
        }
        if (historyId != null) {
            if (sourceSessionId.isNullOrBlank()) {
                return@withContext PreparedResult(ToolResult.Error("读取历史需要发起会话身份", "TERMINAL_HISTORY_UNAVAILABLE"))
            }
            try {
                val scope = historyScopeResolver.capture()
                    ?: return@withContext PreparedResult(ToolResult.Error("任务历史仅用于当前本地容器与工作区", "TERMINAL_HISTORY_UNAVAILABLE"))
                val record = taskHistory.read(historyId, scope, sourceSessionId)
                    ?: return@withContext PreparedResult(ToolResult.Error("未找到属于当前会话与工作区的任务历史", "TERMINAL_HISTORY_NOT_FOUND"))
                if (historyScopeResolver.capture() != scope) {
                    return@withContext PreparedResult(ToolResult.Error("历史读取期间执行来源已变化", "TERMINAL_HISTORY_UNAVAILABLE"))
                }
                return@withContext PreparedResult(ToolResult.Success(historyResult(record, filteredOutput(record.output, filter, regex))))
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                return@withContext PreparedResult(ToolResult.Error("history_id 无效", "INVALID_HISTORY_ID"))
            } catch (e: Exception) {
                return@withContext PreparedResult(ToolResult.Error("任务历史读取失败，不能据此判断执行结果", "TERMINAL_HISTORY_READ_FAILED"))
            }
        }
        val owner = caller ?: return@withContext PreparedResult(ownerRequired())
        val liveAccess = requireNotNull(access)
        liveAccess.checkCurrent()
        if (tabId == null) {
            val list = sessionManager.listOwnedTabs(owner)
            liveAccess.checkCurrent()
            outputCursor.retainOnly(liveAccess.scope, list.map { it.id }.toSet())
            val activeText = if (list.isEmpty()) "当前没有终端标签。" else list.joinToString("\n") {
                val state = if (it.running) "运行中" else "已结束"
                val kind = if (it.isBackground) "后台" else "交互"
                "${it.id}  [$kind/$state]  ${it.title}" + (it.command?.let { c -> "  ($c)" } ?: "") +
                    (it.historyId?.let { id -> "  history_id=$id" } ?: "") +
                    (it.historyError?.let { "  [历史保存失败]" } ?: "") +
                    (it.taskStatus?.let { status -> "  task_status=$status cleanup_status=${it.cleanupStatus}" } ?: "")
            }
            val historyText = try {
                val scope = if (sourceSessionId.isNullOrBlank()) null else historyScopeResolver.capture()
                if (scope == null || sourceSessionId == null) "" else {
                    val records = taskHistory.list(scope, sourceSessionId)
                    if (historyScopeResolver.capture() != scope) {
                        return@withContext PreparedResult(ToolResult.Error("历史列表读取期间执行来源已变化", "TERMINAL_HISTORY_UNAVAILABLE"))
                    }
                    if (records.isEmpty()) "" else "\n\n任务历史（只读，不能作为活终端操作）：\n" + records.joinToString("\n") {
                        "history_id=${it.historyId}  [${it.status.name}]  ${it.title}" +
                            (it.exitCode?.let { code -> "  exit_code=$code" } ?: "  未记录退出码；需核验，不能认定完成")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "\n任务历史读取失败，历史是否存在及执行结果未知。"
            }
            liveAccess.checkCurrent()
            return@withContext PreparedResult(ToolResult.Success(JsonPrimitive(activeText + historyText)), access = liveAccess)
        }
        val output = sessionManager.getOwnedTabOutput(tabId, owner)
            ?: return@withContext PreparedResult(ToolResult.Error("未找到终端标签：$tabId"))
        val tab = sessionManager.listOwnedTabs(owner).firstOrNull { it.id == tabId }
        liveAccess.checkCurrent()
        if (tab == null) {
            outputCursor.clear(liveAccess.scope, tabId)
            return@withContext PreparedResult(ToolResult.Error("未找到终端标签：$tabId"))
        }
        val full = args["full"]?.asPlainString()?.toBooleanStrictOrNull() ?: false
        val pending = outputCursor.prepare(liveAccess.scope, tabId, output, full)
        val filtered = liveOutput(tabId, output, pending.output, filter, regex, tab.taskStatus != null)
        PreparedResult(
            ToolResult.Success(if (tab.taskStatus != null) liveResult(tab, filtered) else JsonPrimitive(filtered)),
            pending,
            liveAccess
        )
    }

    private fun liveOutput(
        tabId: String,
        current: String,
        output: String,
        filter: String?,
        regex: Regex?,
        structured: Boolean
    ): String {
        if (regex != null) {
            val matched = if (output.isEmpty()) emptyList() else filterOutputLines(output, regex)
            return if (matched.isEmpty()) appContext.getString(
                R.string.tool_terminal_filter_no_matches,
                filter,
                outputLineCount(output)
            ) else matched.joinToString("\n")
        }
        if (output.isNotEmpty() || structured) return output
        return if (current.isEmpty()) appContext.getString(R.string.tool_terminal_empty_output, tabId)
        else appContext.getString(R.string.tool_terminal_no_new_output, tabId, outputLineCount(current))
    }

    private fun outputLineCount(output: String): Int = if (output.isEmpty()) 0 else output.lineSequence().count()

    private fun filteredOutput(output: String, filter: String?, regex: Regex?): String {
        if (regex == null) return output
        val matched = filterOutputLines(output, regex)
        return if (matched.isEmpty()) {
            "没有匹配 $filter 的行（原输出共 ${output.lineSequence().count()} 行）。"
        } else matched.joinToString("\n")
    }

    private fun historyResult(record: TerminalTaskRecord, output: String): JsonObject = JsonObject(buildMap {
        put("history_id", JsonPrimitive(record.historyId))
        put("read_only", JsonPrimitive(true))
        put("status", JsonPrimitive(record.status.name))
        put("title", JsonPrimitive(record.title))
        put("started_at", JsonPrimitive(record.startedAt))
        put("updated_at", JsonPrimitive(record.updatedAt))
        record.exitCode?.let { put("exit_code", JsonPrimitive(it)) }
        record.historyError?.let { put("history_error", JsonPrimitive(it)) }
        put("output", JsonPrimitive(output))
        put("snapshot_note", JsonPrimitive("最后成功保存的有界终端快照；未记录退出码不代表成功、失败或仍在运行。历史不会重新执行命令或恢复审批。"))
    })

    /**
     * 关闭终端标签，支持 `tab_ids` 数组一次关闭多个（与 `tab_id` 合并去重）。
     * 单个标签的返回文案保持不变；批量时逐个关闭并汇报未找到的 id。TerminalSessionManager 需主线程。
     */
    private suspend fun close(args: Map<String, JsonElement>, owner: RuntimeOwner, access: OutputAccess): ToolResult = withContext(Dispatchers.Main) {
        access.checkCurrent()
        val ids = (parseTabIds(args["tab_ids"]) + parseTabIds(args["tab_id"])).distinct()
        if (ids.isEmpty()) {
            return@withContext ToolResult.Error("close 操作缺少必需参数：tab_ids 或 tab_id", "MISSING_TAB_ID")
        }
        val closed = mutableListOf<String>()
        val missing = mutableListOf<String>()
        val cleanup = mutableMapOf<String, JsonElement>()
        ids.forEach { id ->
            access.checkCurrent()
            val result = sessionManager.closeOwnedTab(id, owner)
            clearIfMissing(access, id, owner)
            if (result != null) {
                closed += id
                result.cleanup?.let { cleanup[id] = JsonPrimitive(it.name) }
                FileLogger.i(TAG, "关闭终端标签: $id")
            } else {
                missing += id
            }
        }
        when {
            cleanup.isNotEmpty() -> ToolResult.Success(JsonObject(mapOf(
                "closed_tabs" to JsonArray(closed.map(::JsonPrimitive)),
                "missing_tabs" to JsonArray(missing.map(::JsonPrimitive)),
                "cleanup_status" to JsonObject(cleanup)
            )))
            closed.isEmpty() -> ToolResult.Error(
                "未找到终端标签：${missing.joinToString("、")}",
                "TERMINAL_NOT_FOUND"
            )
            closed.size == 1 && missing.isEmpty() ->
                ToolResult.Success(JsonPrimitive("已关闭终端标签 ${closed.first()}。"))
            else -> {
                val text = buildString {
                    append("已关闭终端标签：${closed.joinToString("、")}。")
                    if (missing.isNotEmpty()) append("未找到：${missing.joinToString("、")}。")
                }
                ToolResult.Success(JsonPrimitive(text))
            }
        }
    }

    private fun normalizeKey(key: String): String =
        key.trim().lowercase().replace(" ", "").replace("_", "+").replace("-", "+")

    private fun clearIfMissing(access: OutputAccess, tabId: String, owner: RuntimeOwner) {
        access.checkCurrent()
        val exists = sessionManager.listOwnedTabs(owner).any { it.id == tabId }
        access.checkCurrent()
        if (!exists) outputCursor.clear(access.scope, tabId)
    }

    private fun capturedResult(
        tabId: String,
        owner: RuntimeOwner,
        access: OutputAccess,
        actionLabel: String,
        full: Boolean = false
    ): PreparedResult {
        access.checkCurrent()
        val tab = sessionManager.listOwnedTabs(owner).firstOrNull { it.id == tabId }
        if (tab == null) {
            access.checkCurrent()
            outputCursor.clear(access.scope, tabId)
            return PreparedResult(ToolResult.Error("未找到终端标签：$tabId"))
        }
        val rawOutput = sessionManager.getOwnedTabOutput(tabId, owner)
            ?: return PreparedResult(ToolResult.Error("未找到终端标签：$tabId"))
        access.checkCurrent()
        FileLogger.v(
            TAG,
            "$actionLabel 捕获 tab=$tabId running=${tab.running} 输出 ${rawOutput.length} 字符"
        )
        val pending = outputCursor.prepare(access.scope, tabId, rawOutput, full)
        return PreparedResult(ToolResult.Success(liveResult(tab, pending.output)), pending, access)
    }

    private fun liveResult(tab: TabInfo, output: String): JsonObject = JsonObject(buildMap {
        put("tab_id", JsonPrimitive(tab.id))
        put("running", JsonPrimitive(tab.running))
        put("output", JsonPrimitive(output))
        tab.historyId?.let { put("history_id", JsonPrimitive(it)) }
        tab.historyError?.let { put("history_error", JsonPrimitive(it)) }
        tab.taskStatus?.let {
            put("task_status", JsonPrimitive(it))
            put("exit_known", JsonPrimitive(tab.exitKnown))
            tab.exitCode?.let { code -> put("exit_code", JsonPrimitive(code)) }
        }
        tab.cleanupStatus?.let { put("cleanup_status", JsonPrimitive(it)) }
    })
}
