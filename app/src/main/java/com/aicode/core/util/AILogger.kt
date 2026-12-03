package com.aicode.core.util

import android.content.Context
import android.util.Log
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.io.File
import java.io.Writer
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors

/**
 * AI 提供商「完整请求 / 响应」日志：**每个会话(sessionId)一个文件**，逐次详细落盘每一次
 * 调用的 URL、请求体(body) 与响应(response)，便于在没有抓包工具时离线诊断模型交互问题。
 *
 * 与 [FileLogger]（按天分文件的通用应用日志）相互独立：本类按「会话」维度归档，体量更大、
 * 内容更全（含完整对话历史、工具定义、原始 SSE 流），因此单独成文件、单独清理。
 *
 * 文件落在外部私有目录 `getExternalFilesDir/ai-logs/session-<id>.log`（不可用时回退内部
 * `filesDir/ai-logs/`）。所有写入串行化到单线程后台执行，不阻塞调用方协程。
 * URL、请求体与响应内容可能含凭据或私人信息，分享日志前应检查内容。
 *
 * 不做长度截断：请求/响应体在写入线程里序列化后直接写盘，不构造整段大字符串；原始 SSE 分批
 * 落盘——因此长历史 / 大附件也不会 OOM。单个会话文件超过 20MB 时按份滚动归档（保留最近
 * [MAX_ARCHIVE_FILES] 份，命名 `session-<id>.log.1`、`.2`…），不清空历史。超大 base64 媒体（图片等）
 * 在写入前按 **JSON 结构**（字段名 + 值的形态）脱敏为占位符，避免单行几 MB 撑爆日志文件。
 *
 * 使用前需在 [android.app.Application.onCreate] 调用一次 [init]。
 */
/**
 * 失败异常可实现的接口：携带上游返回的**原始错误响应体**，供会话日志完整记录。
 * 定义在 core 层，[AILogger] 只按此接口取原文，不反向依赖 feature 层的具体异常类型。
 */
interface UpstreamErrorBodyCarrier {
    /** 上游错误响应体原文；为空表示无响应体可记。 */
    val upstreamErrorBody: String?
}

object AILogger {

    private const val TAG = "AILogger"
    private const val MAX_AGE_DAYS = 7
    private const val MAX_FILE_BYTES = 20 * 1024 * 1024 // 单会话文件上限 20MB（每轮重发完整历史，增长快）
    /** 单个会话滚动归档保留的份数（不含当前文件）；超出即丢弃最旧一份。 */
    private const val MAX_ARCHIVE_FILES = 3
    /** 原始 SSE 分批落盘的缓冲阈值（字符）：累积到该量即落盘，避免整段响应驻留内存。 */
    private const val SSE_FLUSH_CHARS = 64 * 1024
    /** 字段名提示为 base64 承载时，值超过该长度即视为媒体数据。 */
    private const val BASE64_MIN_CHARS = 256
    /** 兜底：任意位置连续 base64 字符超过该长度即视为媒体数据（不管字段叫什么）。 */
    private const val BASE64_RUN_CHARS = 1024

    /** 承载 base64 的常见字段名（Anthropic `source.data`、附件 `base64Data`、OpenAI `image_url.url` 等）。 */
    private val BASE64_FIELD_NAMES = setOf("data", "base64Data", "image_data", "url")
    private val LOG_FILE_NAME_REGEX = Regex("session-[A-Za-z0-9_-]*\\.log(?:\\.[1-3])?")

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ai-logger").apply { isDaemon = true }
    }
    private val timestampFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(java.time.ZoneId.systemDefault())
    // 与 Retrofit 的 GsonConverter 行为对齐（默认字段名、忽略 null），额外开启缩进便于阅读，
    // 关掉 HTML 转义避免把 prompt 里的 < > & 转成实体、影响可读性。
    private val gson = GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create()

    @Volatile
    private var logDir: File? = null

    private data class SessionCounter(var sequence: Int = 0, var invalidatedThrough: Int = 0)

    private val lifecycleLock = Any()
    private val counters = mutableMapOf<String, SessionCounter>()
    private val processNonce = UUID.randomUUID().toString().replace("-", "")
    private var levelConfigured = false

    @Volatile
    private var recordingEpoch = 0L

    @Volatile
    var minLevel: LogLevel = LogLevel.VERBOSE
        private set

    fun setMinLevel(level: LogLevel) {
        synchronized(lifecycleLock) {
            levelConfigured = true
            updateMinLevel(level)
        }
    }

    fun isLoggingEnabled(): Boolean = minLevel.ordinal <= LogLevel.DEBUG.ordinal

    private fun updateMinLevel(level: LogLevel) {
        if (isLoggingEnabled() && level.ordinal > LogLevel.DEBUG.ordinal) {
            counters.values.forEach { it.invalidatedThrough = it.sequence }
            recordingEpoch++
        }
        minLevel = level
    }

    /** 初始化日志目录。重复调用安全。 */
    fun init(context: Context) {
        if (logDir != null) return
        val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "ai-logs")
        synchronized(lifecycleLock) {
            if (logDir != null) return
            if (!levelConfigured) updateMinLevel(if (debuggable) LogLevel.VERBOSE else LogLevel.INFO)
            logDir = dir
            ioExecutor.execute {
                runCatching {
                    LoggerFiles.createDirectory(dir)
                    cleanupOldLogs(dir)
                }.onFailure { Log.e(TAG, "初始化 AI 会话日志目录失败", it) }
            }
        }
        FileLogger.i(TAG, "AILogger 初始化完成，AI 会话日志目录: ${dir.absolutePath}")
    }

    /**
     * 记录一次请求的 URL 与请求体，并把本会话计数 +1（作为本次交互的序号）。
     *
     * @return 本次分配的序号 `n`，调用方必须把它原样回传给对应的 [logResponse] /
     *   [logError] / [beginRawSse]，否则同会话内并发请求（如标题生成与主请求并行）
     *   会让 REQUEST 与 RESPONSE/ERROR 的编号错配——响应晚到时读到的是最新计数器值。
     */
    fun logRequest(sessionId: String?, provider: String, model: String, method: String, url: String, body: Any?): Int {
        if (!isLoggingEnabled()) return 0
        val (n, epoch) = synchronized(lifecycleLock) {
            if (!isLoggingEnabled()) return 0
            val counter = counters.getOrPut(sessionId ?: "unknown") { SessionCounter() }
            counter.sequence = Math.incrementExact(counter.sequence)
            counter.sequence to recordingEpoch
        }
        appendToSession(sessionId, epoch) { w ->
            w.write("\n")
            w.write("=".repeat(78))
            w.write("\n")
            w.write("${now()}  REQUEST #$n   [$provider / $model] [call=$processNonce:$n]\n")
            w.write("$method $url\n")
            w.write("--- request body ---\n")
            writeBody(w, body)
            w.write("\n")
        }
        return n
    }

    /** 记录一次非流式响应对象（用 Gson 序列化为 JSON）。[seq] 必须来自对应 [logRequest] 的返回值。 */
    fun logResponse(sessionId: String?, provider: String, body: Any?, seq: Int) {
        val epoch = currentEpoch(sessionId, seq) ?: return
        appendToSession(sessionId, epoch) { w ->
            w.write("${now()}  RESPONSE #$seq   [$provider] [call=$processNonce:$seq]\n")
            w.write("--- response body ---\n")
            writeBody(w, body)
            w.write("\n")
        }
    }

    /**
     * 记录一次请求失败（取消不算失败，不应走到这里）。[seq] 必须来自对应 [logRequest] 的返回值。
     *
     * 若 [throwable] 实现 [UpstreamErrorBodyCarrier] 且带原始错误响应体，会在异常信息之后
     * 追加 `--- error response body ---` 段落记录完整原文（脱敏后），不截断。
     */
    fun logError(sessionId: String?, provider: String, throwable: Throwable, seq: Int) {
        val epoch = currentEpoch(sessionId, seq) ?: return
        appendToSession(sessionId, epoch) { w ->
            w.write("${now()}  ERROR #$seq   [$provider] [call=$processNonce:$seq]\n")
            w.write("${throwable.javaClass.name}: ${throwable.message ?: ""}\n")
            val rawBody = (throwable as? UpstreamErrorBodyCarrier)?.upstreamErrorBody
            if (!rawBody.isNullOrBlank()) {
                w.write("--- error response body ---\n")
                w.write(redactString(rawBody, null))
                w.write("\n")
            }
        }
    }

    /**
     * 开启一次流式响应的原始 SSE 日志句柄：调用方每收到一行就 [RawSseLog.append]，本轮结束
     * （成功 / 失败 / 取消）时在 `finally` 调用 [RawSseLog.finish]。内容分批落盘，不整段驻留内存。
     *
     * @param seq 必须来自对应 [logRequest] 的返回值。
     */
    fun beginRawSse(sessionId: String?, provider: String, seq: Int): RawSseLog =
        RawSseLog(sessionId, provider, seq, currentEpoch(sessionId, seq))

    /** 一次流式响应的原始 SSE 日志缓冲句柄，累积到阈值即分批落盘。 */
    class RawSseLog internal constructor(
        private val sessionId: String?,
        private val provider: String,
        private val seq: Int,
        private val epoch: Long?
    ) {
        private val buffer = StringBuilder()
        private var chunkWritten = false
        private var finished = false

        @Synchronized
        fun append(line: String) {
            if (!isActive()) return
            buffer.append(redactString(line, null)).append('\n')
            if (buffer.length >= SSE_FLUSH_CHARS) flush()
        }

        @Synchronized
        fun finish() {
            if (!isActive()) return
            if (buffer.isNotEmpty()) {
                flush()
            } else if (!chunkWritten) {
                writeChunk("(空响应)\n")
            }
            finished = true
        }

        private fun isActive(): Boolean {
            if (finished) return false
            if (epoch == null || !isCurrentEpoch(epoch)) {
                buffer.setLength(0)
                finished = true
                return false
            }
            return true
        }

        private fun flush() {
            val chunk = buffer.toString()
            buffer.setLength(0)
            chunkWritten = true
            writeChunk(chunk)
        }

        private fun writeChunk(text: String) {
            appendToSession(sessionId, epoch ?: return) { w ->
                w.write("${now()}  RESPONSE #$seq   [$provider / stream] [call=$processNonce:$seq]\n")
                w.write("--- raw SSE ---\n")
                w.write(text)
            }
        }
    }

    private fun currentEpoch(sessionId: String?, seq: Int): Long? {
        if (seq <= 0 || !isLoggingEnabled()) return null
        return synchronized(lifecycleLock) {
            if (!isLoggingEnabled()) return null
            val counter = counters[sessionId ?: "unknown"] ?: return null
            if (seq <= counter.invalidatedThrough || seq > counter.sequence) return null
            recordingEpoch
        }
    }

    private fun isCurrentEpoch(epoch: Long): Boolean = isLoggingEnabled() && recordingEpoch == epoch

    fun logDirectory(): File? = logDir

    /** 返回当前所有会话日志文件，按文件名排序，供占用统计与清理使用。 */
    fun listLogFiles(): List<File> {
        val dir = logDir ?: return emptyList()
        return LoggerFiles.list(dir, ::isLogFileName).sortedBy { it.name }
    }

    fun deleteLogFile(fileName: String): Boolean {
        if (!isLogFileName(fileName)) throw java.io.IOException("无效的 AI 日志文件名: $fileName")
        return LoggerFiles.await(ioExecutor) {
            val dir = logDir ?: return@await false
            LoggerFiles.delete(dir, fileName) != null
        }
    }

    fun clearLogs(): Long = LoggerFiles.await(ioExecutor) {
        val dir = logDir ?: return@await 0L
        LoggerFiles.clear(dir, ::isLogFileName)
    }

    private fun isLogFileName(name: String): Boolean =
        LoggerFiles.isLeafName(name) && LOG_FILE_NAME_REGEX.matches(name)

    private fun now(): String = timestampFormat.format(java.time.Instant.now())

    /** 把 body 脱敏后流式写入 [w]：对象走 Gson 树序列化（不构造整段字符串）。 */
    private fun writeBody(w: Writer, body: Any?) {
        when (body) {
            null -> w.write("null")
            is String -> w.write(redactString(body, null))
            else -> {
                val tree = runCatching { gson.toJsonTree(body) }.getOrNull()
                if (tree == null) {
                    w.write(redactString(body.toString(), null))
                } else {
                    gson.toJson(redactInPlace(tree), w)
                }
            }
        }
    }

    /** 供测试：把 body 按日志脱敏规则序列化为 JSON 文本（不写盘）。 */
    internal fun redactToJson(body: Any?): String =
        java.io.StringWriter().also { writeBody(it, body) }.toString()

    /** 递归遍历 JSON 树，把媒体 base64 就地替换为占位符（树由 [GsonBuilder] 新生成，可安全修改）。 */
    private fun redactInPlace(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> {
            element.keySet().toList().forEach { key ->
                val value = element.get(key)
                when {
                    value is JsonObject || value is JsonArray -> redactInPlace(value)
                    value is JsonPrimitive && value.isString ->
                        element.add(key, JsonPrimitive(redactString(value.asString, key)))
                }
            }
            element
        }
        is JsonArray -> {
            for (i in 0 until element.size()) {
                val value = element.get(i)
                when {
                    value is JsonObject || value is JsonArray -> redactInPlace(value)
                    value is JsonPrimitive && value.isString ->
                        element.set(i, JsonPrimitive(redactString(value.asString, null)))
                }
            }
            element
        }
        else -> element
    }

    /**
     * 单个字符串值的脱敏：把内联 data URL、按字段名判定的裸 base64、以及任意位置超长 base64 串
     * 替换为占位符。只在单个值内匹配，不跨字段，避免全文正则那种「换个格式就漏」的脆弱。
     */
    private fun redactString(value: String, key: String?): String {
        if (value.isEmpty()) return value
        var out = DATA_URL_REGEX.replace(value) { m -> "[base64 omitted: ${m.value.length} chars]" }
        if (key != null && key in BASE64_FIELD_NAMES && out.length >= BASE64_MIN_CHARS && out.all { it.isBase64Char() }) {
            return "[base64 omitted: ${out.length} chars]"
        }
        out = LONG_BASE64_RUN_REGEX.replace(out) { m -> "[base64 omitted: ${m.value.length} chars]" }
        return out
    }

    private fun Char.isBase64Char(): Boolean =
        this in 'A'..'Z' || this in 'a'..'z' || this in '0'..'9' ||
            this == '+' || this == '/' || this == '=' || this == '_' || this == '-'

    /** 在后台单线程上打开会话日志文件（追加模式）执行写入块；文件超上限则先滚动归档。 */
    private fun appendToSession(sessionId: String?, epoch: Long, block: (Writer) -> Unit) {
        if (!isCurrentEpoch(epoch)) return
        val dir = logDir ?: return
        val safeId = (sessionId ?: "unknown").replace(Regex("[^A-Za-z0-9_-]"), "_")
        ioExecutor.execute {
            if (!isCurrentEpoch(epoch)) return@execute
            runCatching {
                LoggerFiles.directory(dir) ?: throw NoSuchFileException(dir.path)
                val file = File(dir, "session-$safeId.log")
                if ((LoggerFiles.regularFile(file.toPath())?.size() ?: 0L) > MAX_FILE_BYTES) rotate(file)
                if (!isCurrentEpoch(epoch)) return@execute
                LoggerFiles.appendWriter(file).use { w ->
                    if (!isCurrentEpoch(epoch)) return@use
                    block(w)
                    w.flush()
                }
            }.onFailure { Log.e(TAG, "写入 AI 会话日志失败", it) }
        }
    }

    /**
     * 会话日志滚动归档：`session-<id>.log` → `.1` → `.2` → …，超过 [MAX_ARCHIVE_FILES] 份丢弃最旧。
     * 在 [appendToSession] 的写入线程上调用，与追加写同线程，无并发。
     */
    private fun rotate(file: File) {
        val dir = file.parentFile ?: return
        LoggerFiles.delete(dir, "${file.name}.$MAX_ARCHIVE_FILES")
        for (i in MAX_ARCHIVE_FILES - 1 downTo 1) {
            val src = File(dir, "${file.name}.$i").toPath()
            val target = File(dir, "${file.name}.${i + 1}").toPath()
            if (LoggerFiles.regularFile(src) != null) {
                LoggerFiles.regularFile(target)
                Files.move(src, target, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        val target = File(dir, "${file.name}.1").toPath()
        LoggerFiles.regularFile(target)
        Files.move(file.toPath(), target, StandardCopyOption.REPLACE_EXISTING)
    }

    /** 删除超过 [MAX_AGE_DAYS] 天未更新的会话日志文件。 */
    private fun cleanupOldLogs(dir: File) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_DAYS * 24L * 60 * 60 * 1000
        LoggerFiles.list(dir, ::isLogFileName).forEach { file ->
            val modified = LoggerFiles.regularFile(file.toPath())?.lastModifiedTime()?.toMillis() ?: return@forEach
            if (modified < cutoff) LoggerFiles.delete(dir, file.name)
        }
    }

    /** 内联 base64 data URL（`data:<mime>;base64,...`，mime 可为空/任意）。 */
    private val DATA_URL_REGEX = Regex("data:[A-Za-z0-9.+/-]*;base64,[A-Za-z0-9+/=_-]{$BASE64_MIN_CHARS,}")
    /** 兜底：任意位置 ≥ [BASE64_RUN_CHARS] 的连续 base64 字符。 */
    private val LONG_BASE64_RUN_REGEX = Regex("[A-Za-z0-9+/=_-]{$BASE64_RUN_CHARS,}")
}
