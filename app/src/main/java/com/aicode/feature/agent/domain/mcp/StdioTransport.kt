package com.aicode.feature.agent.domain.mcp

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.ContainerProfile
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCapture
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCommands
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeProcess
import com.aicode.feature.agent.domain.container.runtime.LocalRuntimeCleanup
import com.aicode.feature.agent.domain.container.runtime.RuntimeOwnerKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.BufferedWriter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * MCP「stdio」传输实现：把 MCP server 作为容器内的长驻子进程跑起来，
 * 往其 **stdin** 写一行 JSON-RPC、从其 **stdout** 读一行 JSON-RPC（NDJSON），
 * **stderr** 仅作为 server 日志单独消费、不污染协议流。
 *
 * 进程由 [LinuxContainerEngine.startStdioProcess] 在 proot 容器内拉起（如 `npx -y some-server`），
 * 首次 [request]/[notify] 时惰性启动（[startMutex] 串行化）。stdout 读循环把每条带 id 的响应路由到
 * 对应的 pending [CompletableDeferred]；server 主动发来的请求/通知（带 method）当前不支持，记录后忽略。
 *
 * 与 [StreamableHttpTransport] 对等：协议错误以 [McpException] 抛出，由 [McpClient]/[McpManager]
 * 按 server 粒度兜底，单个 server 失败不影响其它 server 与整个 Agent。
 */
class StdioTransport(
    private val serverName: String,
    private val engine: LinuxContainerEngine,
    private val program: String,
    private val programArgs: List<String>,
    private val projectPath: String?,
    private val extraEnv: Map<String, String> = emptyMap(),
    private val runtimeProfile: ContainerProfile = ContainerProfile.BUILTIN_ALPINE,
    private val json: Json = DEFAULT_JSON,
    private val runtimeCommands: LocalRuntimeCommands? = null,
    private val runtimeCapture: LocalRuntimeCapture? = null,
    private val checkSource: () -> Unit = {},
    private val sourceChanges: Flow<Unit> = emptyFlow(),
    private val onClosed: (StdioTransport) -> Unit = {}
) : McpTransport {

    private companion object {
        const val TAG = "McpStdioTransport"

        /** 单次请求等待响应的上限：首跑 `npx -y` 可能要联网下载，给足时间。 */
        const val REQUEST_TIMEOUT_MS = 120_000L

        /** stdout 关闭后等进程退出的上限：用于取退出码。 */
        const val EXIT_WAIT_MS = 2_000L

        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        val DEFAULT_JSON = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val startMutex = Mutex()
    private val writeMutex = Mutex()
    private val idCounter = AtomicLong(0)

    /** 已发出、等待响应的请求：id → 待完成的响应。 */
    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonRpcResponse>>()

    @Volatile private var process: Process? = null
    @Volatile private var writer: BufferedWriter? = null
    @Volatile internal var isClosed = false
        private set
    private val lifecycleLock = Any()

    init {
        scope.launch {
            sourceChanges.collect {
                try { checkCurrent() } catch (_: Exception) { close() }
            }
        }
    }

    internal fun checkCurrent() {
        if (isClosed) throw McpException(message = "[$serverName] transport is closed")
        try {
            checkSource()
            runtimeCapture?.checkCurrent()
        } catch (failure: Exception) {
            close()
            throw failure
        }
    }

    override suspend fun request(method: String, params: JsonObject?): JsonRpcResponse {
        ensureStarted()
        val id = idCounter.incrementAndGet()
        val payload = JsonRpcRequest(id = id, method = method, params = params)
        val deferred = CompletableDeferred<JsonRpcResponse>()
        pending[id] = deferred
        FileLogger.d(TAG, "→ [$serverName] $method id=$id")

        try {
            writeLine(json.encodeToString(JsonRpcRequest.serializer(), payload))
        } catch (e: Exception) {
            pending.remove(id)
            if (e is CancellationException) throw e
            throw McpException(message = "[$serverName] 写入 stdin 失败: ${e.message}", cause = e)
        }

        val response = try { withTimeoutOrNull(REQUEST_TIMEOUT_MS) { deferred.await() } }
            finally { pending.remove(id) }
        if (response == null) {
            pending.remove(id)
            throw McpException(message = "[$serverName] 请求 $method 超时（${REQUEST_TIMEOUT_MS}ms）")
        }
        checkCurrent()
        response.error?.let {
            throw McpException(rpcCode = it.code, message = "$method 返回错误 [${it.code}] ${it.message}")
        }
        return response
    }

    override suspend fun notify(method: String, params: JsonObject?) {
        ensureStarted()
        val payload = JsonRpcNotification(method = method, params = params)
        FileLogger.d(TAG, "→ notify [$serverName] $method")
        try { writeLine(json.encodeToString(JsonRpcNotification.serializer(), payload)) }
        catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            FileLogger.w(TAG, "[$serverName] notification $method could not be sent")
        }
    }

    override fun close() {
        val owned = synchronized(lifecycleLock) {
            if (isClosed) return
            isClosed = true
            val captured = process
            process = null
            writer = null
            captured
        }
        failAllPending("transport is closed")
        if (owned == null) scope.cancel() else stopOwned(owned)
        onClosed(this)
    }

    private fun stopOwned(owned: Process) {
        val stopRequested = runCatching {
            if (owned is LocalRuntimeProcess) owned.stop() else owned.destroy()
        }.isSuccess
        cleanupScope.launch {
            try {
                val verified = stopRequested && if (owned is LocalRuntimeProcess) {
                    withTimeoutOrNull(10_000L) { owned.awaitCleanup() } == LocalRuntimeCleanup.VERIFIED
                } else owned.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS)
                if (!verified) FileLogger.w(TAG, "[$serverName] process cleanup is unknown")
            } finally {
                runCatching { owned.outputStream.close() }
                runCatching { owned.inputStream.close() }
                runCatching { owned.errorStream.close() }
                scope.cancel()
                cleanupScope.cancel()
            }
        }
    }

    /** 惰性启动子进程并挂上 stdout 读循环 / stderr 排空。串行化避免并发重复启动。 */
    private suspend fun ensureStarted() = startMutex.withLock {
        checkCurrent()
        if (process != null) return@withLock
        val startup = scope.async { startOwned() }
        try { startup.await() } catch (failure: Exception) {
            close()
            startup.cancel()
            throw failure
        }
    }

    private suspend fun startOwned() {
        checkCurrent()
        FileLogger.i(TAG, "[$serverName] starting stdio server")
        var acquired: Process? = null
        try {
            val p = if (runtimeProfile.isChroot) {
                val capture = runtimeCapture ?: throw McpException(message = "MCP runtime authorization is required for this server source")
                if (capture.owner.kind != RuntimeOwnerKind.MCP || capture.profileId != runtimeProfile.id) {
                    throw McpException(message = "MCP runtime capture belongs to another execution source")
                }
                val commands = runtimeCommands ?: throw McpException(message = "MCP runtime commands are unavailable")
                commands.startStdio(capture, program, programArgs, extraEnv = extraEnv)
            } else {
                engine.startStdioProcess(program, programArgs, projectPath, extraEnv, runtimeProfile)
            }
            acquired = p
            currentCoroutineContext().ensureActive()
            synchronized(lifecycleLock) {
                checkCurrent()
                writer = p.outputStream.bufferedWriter()
                process = p
                acquired = null
            }
            scope.launch { readLoop(p) }
            scope.launch { drainStderr(p) }
        } catch (failure: Exception) {
            if (failure is CancellationException || failure is McpException) throw failure
            throw McpException(message = "[$serverName] stdio process could not start", cause = failure)
        } finally {
            acquired?.let(::stopOwned)
        }
    }

    /** 同步化写入一行（多个并发请求共享一条 stdin）。 */
    private suspend fun writeLine(line: String) = writeMutex.withLock {
        checkCurrent()
        val w = writer ?: throw McpException(message = "[$serverName] transport 未启动")
        withContext(Dispatchers.IO) {
            w.write(line)
            w.write("\n")
            w.flush()
            checkCurrent()
        }
    }

    /** 逐行读 stdout，把每条响应按 id 路由到对应 pending；非响应（带 method 或不可解析）忽略。 */
    private fun readLoop(p: Process) {
        val reader = p.inputStream.bufferedReader()
        try {
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue

                val obj = runCatching { json.parseToJsonElement(line) as? JsonObject }.getOrNull()
                if (obj == null) {
                    // 提到 INFO 且不截断：规范要求 stdout 只走协议，非 JSON 输出多为 server 启动横幅或 npx 交互提示，
                    // 是排查启动失败的关键线索；若只在 DEBUG 记录，release 包（minLevel=INFO）会看不到。
                    FileLogger.i(TAG, "[$serverName] 跳过非 JSON 行: $line")
                    continue
                }
                // 带 method 的是 server→client 的请求/通知（如 sampling/roots），当前不支持，忽略。
                if (obj.containsKey("method")) {
                    FileLogger.d(TAG, "[$serverName] 忽略 server 主动消息: ${obj["method"]}")
                    continue
                }

                val resp = runCatching { json.decodeFromJsonElement(JsonRpcResponse.serializer(), obj) }.getOrNull()
                if (resp?.id == null) {
                    FileLogger.d(TAG, "[$serverName] 跳过无 id 响应")
                    continue
                }
                val deferred = pending.remove(resp.id)
                if (deferred == null) {
                    FileLogger.w(TAG, "[$serverName] 收到无匹配请求的响应 id=${resp.id}")
                } else {
                    deferred.complete(resp)
                }
            }
        } catch (e: Exception) {
            FileLogger.w(TAG, "[$serverName] stdout 读循环异常结束: ${e.message}")
        } finally {
            FileLogger.i(TAG, "[$serverName] stdout 已结束（进程可能已退出）")
            failAllPending("server stdout 已关闭")
            close()
            logExitCode(p)
        }
    }

    /**
     * stdout 关闭后进程通常随即退出，取退出码记一笔——安装失败/异常终止时可直接看到 `exitCode` 非 0，
     * 无需仅凭 stderr 内容反推。进程尚未退出则在 [EXIT_WAIT_MS] 内等一等；等不到就跳过。
     */
    private fun logExitCode(p: Process) {
        val exited = runCatching { p.waitFor(EXIT_WAIT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        val code = if (exited) runCatching { p.exitValue() }.getOrNull() else null
        if (code == null) return
        if (code == 0) {
            FileLogger.i(TAG, "[$serverName] 进程已退出 exitCode=0")
        } else {
            FileLogger.w(TAG, "[$serverName] 进程已退出 exitCode=$code")
        }
    }

    /** server 的诊断日志写在 stderr，单独排空并记录（npx 拉包输出也在这，提到 INFO 便于定位安装失败）。 */
    private fun drainStderr(p: Process) {
        val reader = p.errorStream.bufferedReader()
        runCatching {
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isNotBlank()) FileLogger.i(TAG, "[$serverName] stderr: $line")
            }
        }
    }

    /** 让所有在途请求以异常收尾（进程退出 / 关闭时调用），避免调用方永久挂起。 */
    private fun failAllPending(reason: String) {
        pending.keys.toList().forEach { id ->
            pending.remove(id)?.completeExceptionally(McpException(message = "[$serverName] $reason"))
        }
    }
}
