package com.aicode.feature.agent.domain.shizuku

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class ShizukuPluginExit(val exitCode: Int, val drainComplete: Boolean)

internal class ShizukuPluginCommand(
    private val start: () -> Process,
    private val output: OutputStream,
    private val cancellation: Closeable,
    private val isCancelled: (Int) -> Boolean,
    private val drainTimeoutMs: Long = 2_000L
) {
    fun execute(timeoutMs: Int): ShizukuPluginExit {
        var process: Process? = null
        var reader: Thread? = null
        var input: InputStream? = null
        val drained = AtomicBoolean()
        val readFailure = AtomicReference<Throwable?>()
        try {
            if (isCancelled(0)) return ShizukuPluginExit(EXIT_CANCELLED, false)
            val running = start()
            process = running
            runCatching { running.outputStream.close() }
            val source = running.inputStream
            input = source
            reader = Thread({
                try {
                    output.use { target ->
                        source.use { it.copyTo(target, 8192) }
                        target.flush()
                    }
                    drained.set(true)
                } catch (failure: Throwable) {
                    readFailure.set(failure)
                } finally {
                    runCatching { output.close() }
                }
            }, "shizuku-plugin-output").apply { isDaemon = true; start() }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceIn(1_000, 1_800_000).toLong())
            var exitCode: Int? = null
            var drainDeadline = Long.MAX_VALUE
            while (true) {
                if (isCancelled(0)) return ShizukuPluginExit(EXIT_CANCELLED, false)
                if (readFailure.get() != null) return ShizukuPluginExit(EXIT_FAILURE, false)
                if (exitCode == null && running.waitFor(0, TimeUnit.MILLISECONDS)) {
                    exitCode = running.exitValue()
                    drainDeadline = minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(drainTimeoutMs))
                }
                val now = System.nanoTime()
                if (now >= deadline) return ShizukuPluginExit(EXIT_TIMEOUT, false)
                if (now >= drainDeadline) return ShizukuPluginExit(EXIT_DRAIN_INCOMPLETE, false)
                if (exitCode != null && drained.get()) return ShizukuPluginExit(exitCode, true)
                val waitMs = TimeUnit.NANOSECONDS.toMillis(minOf(deadline, drainDeadline) - now).coerceIn(1L, 50L).toInt()
                if (isCancelled(waitMs)) return ShizukuPluginExit(EXIT_CANCELLED, false)
            }
        } catch (_: Exception) {
            return ShizukuPluginExit(EXIT_FAILURE, false)
        } finally {
            runCatching { output.close() }
            runCatching { cancellation.close() }
            val cleaning = Thread({
                runCatching { process?.destroy() }
                runCatching { if (process?.isAlive == true) process?.destroyForcibly() }
                runCatching { input?.close() }
            }, "shizuku-plugin-cleanup").apply { isDaemon = true; start() }
            val cleanupDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(drainTimeoutMs)
            runCatching { cleaning.join(drainTimeoutMs) }
            val remaining = TimeUnit.NANOSECONDS.toMillis(cleanupDeadline - System.nanoTime())
            if (remaining > 0) runCatching { reader?.join(remaining) }
        }
    }

    companion object {
        const val EXIT_FAILURE = -1
        const val EXIT_TIMEOUT = -1000
        const val EXIT_CANCELLED = -1001
        const val EXIT_DRAIN_INCOMPLETE = -1002
    }
}
