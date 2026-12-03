package com.aicode.core.util

import android.content.Context
import android.util.Log
import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * 日志等级，由低到高。[NONE] 用作阈值时关闭一切输出（没有任何等级 ≥ NONE）。
 *
 * 顺序即严重程度：阈值 [FileLogger.minLevel] 之下的日志（logcat 与落盘）都会被丢弃。
 */
enum class LogLevel {
    VERBOSE, DEBUG, INFO, WARN, ERROR, NONE
}

/**
 * 把日志落盘到 App 的内部存储，方便在没有连接 adb 的情况下调试。
 *
 * 日志写到外部私有目录 `getExternalFilesDir/logs/` 下（不可用时回退到内部 `filesDir/logs/`），
 * 按天分文件（log-yyyy-MM-dd.txt）。外部私有目录可通过文件管理器在
 * `/storage/emulated/0/Android/data/<包名>/files/logs/` 直接查看，无需 root。
 * 所有写入都串行化到单线程后台执行，避免阻塞主线程与多线程交错。同时镜像一份到 [android.util.Log]。
 *
 * 支持按等级过滤：低于 [minLevel] 的日志（含 logcat 镜像与落盘）一律跳过。等级由
 * `LogSettingsRepository` 持久化、`AIEditorApp` 在启动与设置变更时通过 [setMinLevel] 同步。
 * 开发期默认 [LogLevel.VERBOSE]（全量记录）。
 *
 * 使用前需在 [Application.onCreate] 调用一次 [init]。
 */
object FileLogger {

    private const val TAG = "FileLogger"
    private const val MAX_AGE_DAYS = 7
    private const val MAX_FILE_BYTES = 5 * 1024 * 1024 // 单个日志文件上限 5MB（VERBOSE 下增长较快）
    /** 合并 flush 的延迟：一批日志写完静默这么久即落盘。ERROR 级不等延迟，立即落。 */
    private const val FLUSH_DELAY_MS = 500L
    private val LOG_FILE_NAME_REGEX = Regex("log-\\d{4}-\\d{2}-\\d{2}\\.txt")

    /** 单线程串行执行全部落盘动作，同时用作延迟合并 flush 的调度器。 */
    private val ioExecutor = ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "file-logger").apply { isDaemon = true }
    }
    private val fileNameFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(java.time.ZoneId.systemDefault())
    private val timestampFormat = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS").withZone(java.time.ZoneId.systemDefault())

    @Volatile
    private var logDir: File? = null

    // 以下字段仅由 ioExecutor 单线程访问，无需同步。
    private var writer: java.io.BufferedWriter? = null
    private var writerDate: String? = null
    private var flushScheduled = false

    /** 当前最低记录等级；低于它的日志一律跳过。默认按构建类型：debug=VERBOSE（开发期全量），release=INFO。 */
    @Volatile
    var minLevel: LogLevel = LogLevel.VERBOSE
        private set

    /** 设置最低记录等级（线程安全）。由设置项/启动同步调用。 */
    fun setMinLevel(level: LogLevel) {
        if (minLevel != level) {
            minLevel = level
            // 等级变更本身用 logcat 记录，避免被新阈值过滤掉
            Log.i(TAG, "日志等级切换为 $level")
        }
    }

    private fun shouldLog(level: LogLevel): Boolean = level.ordinal >= minLevel.ordinal

    /** 初始化日志目录。重复调用安全。 */
    fun init(context: Context) {
        if (logDir != null) return
        // 优先外部私有目录，便于用户用文件管理器查看；不可用时回退内部存储。
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "logs")
        logDir = dir
        // 默认等级按构建类型兜底：release 不开全量 VERBOSE（AI 高频工具日志会持续刷盘）。
        // 仅当从未设置过时生效——用户/持久化设置随后经 setMinLevel 覆盖，永远优先。
        val debuggable = (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (minLevel == LogLevel.VERBOSE) {
            minLevel = if (debuggable) LogLevel.VERBOSE else LogLevel.INFO
        }
        ioExecutor.execute {
            runCatching {
                LoggerFiles.createDirectory(dir)
                cleanupOldLogs(dir)
            }.onFailure { Log.e(TAG, "初始化日志目录失败", it) }
        }
        i(TAG, "FileLogger 初始化完成，日志目录: ${dir.absolutePath}")
    }

    fun v(tag: String, message: String) {
        if (!shouldLog(LogLevel.VERBOSE)) return
        Log.v(tag, message)
        write("VERBOSE", tag, message, null)
    }

    fun d(tag: String, message: String) {
        if (!shouldLog(LogLevel.DEBUG)) return
        Log.d(tag, message)
        write("DEBUG", tag, message, null)
    }

    fun i(tag: String, message: String) {
        if (!shouldLog(LogLevel.INFO)) return
        Log.i(tag, message)
        write("INFO", tag, message, null)
    }

    internal fun memoryCheckpoint(
        tag: String,
        stage: String,
        elapsedMs: Long? = null,
        details: String = ""
    ) {
        if (!shouldLog(LogLevel.INFO)) return
        val runtime = Runtime.getRuntime()
        val usedKiB = (runtime.totalMemory() - runtime.freeMemory()) / 1024
        val maxKiB = runtime.maxMemory() / 1024
        i(tag, buildString {
            append("[memory] stage=").append(stage)
            append(" heapKiB=").append(usedKiB).append('/').append(maxKiB)
            if (elapsedMs != null) append(" elapsedMs=").append(elapsedMs)
            if (details.isNotEmpty()) append(' ').append(details)
        })
    }

    fun w(tag: String, message: String, throwable: Throwable? = null) {
        if (!shouldLog(LogLevel.WARN)) return
        Log.w(tag, message, throwable)
        write("WARN", tag, message, throwable)
    }

    fun e(tag: String, message: String, throwable: Throwable? = null) {
        if (!shouldLog(LogLevel.ERROR)) return
        Log.e(tag, message, throwable)
        write("ERROR", tag, message, throwable)
    }

    /** 日志目录（未初始化时为 null）。供崩溃 tombstone 等附属文件与主日志放在一起。 */
    fun logDirectory(): File? = logDir

    /** 返回当前所有日志文件，按文件名（即日期）排序，供"查看日志"等界面使用。 */
    fun listLogFiles(): List<File> {
        val dir = logDir ?: return emptyList()
        return LoggerFiles.list(dir, ::isLogFileName).sortedBy { it.name }
    }

    fun listCrashTraceFiles(): List<File> {
        val dir = crashTraceDirectory() ?: return emptyList()
        return LoggerFiles.list(dir).sortedByDescending {
            LoggerFiles.regularFile(it.toPath())?.lastModifiedTime()?.toMillis() ?: 0L
        }
    }

    fun writeCrashTrace(fileName: String, bytes: ByteArray, maxFiles: Int): File? {
        if (!LoggerFiles.isLeafName(fileName)) throw IOException("无效的崩溃追踪文件名: $fileName")
        require(maxFiles > 0) { "崩溃追踪保留数量必须为正数" }
        return LoggerFiles.await(ioExecutor) {
            val root = logDir ?: return@await null
            LoggerFiles.directory(root) ?: throw NoSuchFileException(root.path)
            val dir = File(root, "crash-traces")
            LoggerFiles.createDirectory(dir)
            val target = File(dir, fileName)
            LoggerFiles.regularFile(target.toPath())
            Files.write(
                target.toPath(), bytes, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                StandardOpenOption.TRUNCATE_EXISTING, NOFOLLOW_LINKS
            )
            LoggerFiles.list(dir).sortedWith(
                compareByDescending<File> {
                    LoggerFiles.regularFile(it.toPath())?.lastModifiedTime()?.toMillis() ?: 0L
                }.thenBy { it.name != fileName }.thenBy { it.name }
            ).drop(maxFiles).forEach { LoggerFiles.delete(dir, it.name) }
            LoggerFiles.regularFile(target.toPath()) ?: throw NoSuchFileException(target.path)
            target
        }
    }

    fun deleteLogFile(fileName: String): Boolean {
        if (!isLogFileName(fileName)) throw IOException("无效的应用日志文件名: $fileName")
        return LoggerFiles.await(ioExecutor) {
            val dir = logDir ?: return@await false
            if (writerDate?.let { "log-$it.txt" } == fileName) closeWriter()
            LoggerFiles.delete(dir, fileName) != null
        }
    }

    fun deleteCrashTraceFile(fileName: String): Boolean {
        if (!LoggerFiles.isLeafName(fileName)) throw IOException("无效的崩溃追踪文件名: $fileName")
        return LoggerFiles.await(ioExecutor) {
            val dir = crashTraceDirectory() ?: return@await false
            LoggerFiles.delete(dir, fileName) != null
        }
    }

    fun clearCrashTraces(): Long = LoggerFiles.await(ioExecutor) {
        val dir = crashTraceDirectory() ?: return@await 0L
        LoggerFiles.clear(dir)
    }

    /**
     * 删除全部日志文件，返回释放的字节数。
     *
     * 删除动作必须排到 [ioExecutor] 上：当天的文件正被 [writer] 持有句柄，不先关闭并清掉日期标记，
     * 后续写入会继续落进已删除的 inode，日志静默丢失直到跨天换文件。
     */
    fun clearLogs(): Long = LoggerFiles.await(ioExecutor) {
        val dir = logDir ?: return@await 0L
        closeWriter()
        LoggerFiles.clear(dir, ::isLogFileName)
    }

    private fun isLogFileName(name: String): Boolean =
        LoggerFiles.isLeafName(name) && LOG_FILE_NAME_REGEX.matches(name)

    private fun crashTraceDirectory(): File? {
        val dir = logDir ?: return null
        LoggerFiles.directory(dir) ?: return null
        return File(dir, "crash-traces")
    }

    private fun closeWriter() {
        val previous = writer
        writer = null
        writerDate = null
        flushScheduled = false
        previous?.close()
    }

    private fun write(level: String, tag: String, message: String, throwable: Throwable?) {
        val dir = logDir ?: return // 未初始化则只走 logcat，不落盘
        val now = java.time.Instant.now()
        ioExecutor.execute {
            runCatching {
                val redacted = MediaRedactor.redact(message)
                val line = buildString {
                    append(timestampFormat.format(now))
                    append(" ").append(level)
                    append(" [").append(tag).append("] ")
                    append(redacted)
                    if (throwable != null) append("\n").append(stackTraceToString(throwable))
                    append("\n")
                }
                val date = fileNameFormat.format(now)
                val file = File(dir, "log-$date.txt")
                LoggerFiles.directory(dir) ?: throw NoSuchFileException(dir.path)
                val size = LoggerFiles.regularFile(file.toPath())?.size() ?: 0L
                // 跨天换文件；单文件超上限则重置重开。writer 仅本线程访问。
                // 一律追加打开：进程重启、同一天二次启动都不能清掉已写下的日志。
                if (writerDate != date) {
                    closeWriter()
                    writer = LoggerFiles.appendWriter(file)
                    writerDate = date
                } else if (size > MAX_FILE_BYTES) {
                    closeWriter()
                    Files.newBufferedWriter(
                        file.toPath(), Charsets.UTF_8, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING, NOFOLLOW_LINKS
                    ).use { it.write("--- 日志文件超过 ${MAX_FILE_BYTES / 1024 / 1024}MB 已重置 ---\n") }
                    writer = LoggerFiles.appendWriter(file)
                    writerDate = date
                }
                writer?.append(line)
                // ERROR 立即落盘；其余合并到 FLUSH_DELAY_MS 后统一 flush。
                // 缓冲期间进程被系统杀掉会丢最后这几百毫秒的日志，不能再攒到更大的阈值。
                if (level == "ERROR") {
                    flushWriter()
                } else if (!flushScheduled) {
                    flushScheduled = true
                    ioExecutor.schedule({ runCatching { flushWriter() } }, FLUSH_DELAY_MS, TimeUnit.MILLISECONDS)
                }
            }.onFailure {
                Log.e(TAG, "写入日志失败", it)
            }
        }
    }

    /**
     * 同步 flush 缓冲日志（崩溃处理器等紧急路径调用）。
     * 提交到 ioExecutor 队列尾部执行，保证此前排队的追加都已落盘；调用方线程最多阻塞 2s。
     */
    fun flushSync() {
        val latch = java.util.concurrent.CountDownLatch(1)
        ioExecutor.execute {
            flushWriter()
            latch.countDown()
        }
        runCatching { latch.await(2, java.util.concurrent.TimeUnit.SECONDS) }
    }

    /** 把缓冲日志推到底层文件。只允许在 [ioExecutor] 单线程上调用。 */
    private fun flushWriter() {
        runCatching { writer?.flush() }
        flushScheduled = false
    }

    private fun stackTraceToString(throwable: Throwable): String {
        val sw = StringWriter()
        throwable.printStackTrace(PrintWriter(sw))
        return sw.toString().trimEnd()
    }

    /** 删除超过 [MAX_AGE_DAYS] 天的日志文件。 */
    private fun cleanupOldLogs(dir: File) {
        val cutoff = System.currentTimeMillis() - MAX_AGE_DAYS * 24L * 60 * 60 * 1000
        LoggerFiles.list(dir, ::isLogFileName).forEach { file ->
            val modified = LoggerFiles.regularFile(file.toPath())?.lastModifiedTime()?.toMillis() ?: return@forEach
            if (modified < cutoff) LoggerFiles.delete(dir, file.name)
        }
    }
}

internal object LoggerFiles {
    fun isLeafName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == '\u0000' }

    fun directory(dir: File): Path? {
        val path = dir.toPath()
        val attributes = attributes(path) ?: return null
        if (!attributes.isDirectory) throw IOException("日志目录不是普通目录: $dir")
        return path
    }

    fun createDirectory(dir: File) {
        if (directory(dir) != null) return
        try {
            Files.createDirectory(dir.toPath())
        } catch (error: java.nio.file.FileAlreadyExistsException) {
            directory(dir) ?: throw error
        }
    }

    fun regularFile(path: Path): BasicFileAttributes? {
        val attributes = attributes(path) ?: return null
        if (!attributes.isRegularFile) throw IOException("日志文件不是普通文件: $path")
        return attributes
    }

    fun list(dir: File, accepts: (String) -> Boolean = ::isLeafName): List<File> {
        val path = directory(dir) ?: return emptyList()
        return Files.newDirectoryStream(path).use { entries ->
            entries.filter { accepts(it.fileName.toString()) && attributes(it)?.isRegularFile == true }
                .map { it.toFile() }
        }
    }

    fun delete(dir: File, name: String): Long? {
        require(isLeafName(name))
        val path = directory(dir)?.resolve(name) ?: return null
        val attributes = regularFile(path) ?: return null
        return try {
            Files.delete(path)
            attributes.size()
        } catch (_: NoSuchFileException) {
            null
        }
    }

    fun clear(dir: File, accepts: (String) -> Boolean = ::isLeafName): Long =
        list(dir, accepts).sumOf { delete(dir, it.name) ?: 0L }

    fun appendWriter(file: File): java.io.BufferedWriter =
        Files.newBufferedWriter(
            file.toPath(), Charsets.UTF_8, StandardOpenOption.CREATE,
            StandardOpenOption.WRITE, StandardOpenOption.APPEND, NOFOLLOW_LINKS
        )

    fun <T> await(executor: ExecutorService, action: () -> T): T {
        val task = executor.submit(Callable { action() })
        try {
            return task.get(5, TimeUnit.SECONDS)
        } catch (error: TimeoutException) {
            task.cancel(false)
            throw IOException("等待日志文件操作超时", error)
        } catch (error: InterruptedException) {
            task.cancel(false)
            Thread.currentThread().interrupt()
            throw IOException("等待日志文件操作被中断", error)
        } catch (error: ExecutionException) {
            throw error.cause ?: error
        }
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }
}
