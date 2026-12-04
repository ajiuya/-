package com.aicode.feature.agent.domain.shizuku

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.aicode.feature.agent.domain.container.BoundedOutput
import com.aicode.feature.agent.domain.container.MAX_UNBOUNDED_CHARS
import com.aicode.feature.agent.domain.container.readCommandOutputChunks
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

internal class ShizukuOutputTooLargeException : IOException("Shizuku command output exceeds its limit")

internal fun readShizukuPluginOutput(input: InputStream, checkActive: () -> Unit): String {
    val output = BoundedOutput.hardCapped(MAX_UNBOUNDED_CHARS)
    readCommandOutputChunks(input) { chunk ->
        checkActive()
        output.append(chunk)
        if (output.truncated) throw ShizukuOutputTooLargeException()
    }
    checkActive()
    return output.build()
}

internal class ShizukuPluginPipes : AutoCloseable {
    private val output = ParcelFileDescriptor.createPipe()
    private val cancellation = try {
        ParcelFileDescriptor.createPipe()
    } catch (failure: Throwable) {
        output.forEach { runCatching { it.close() } }
        throw failure
    }
    private val closed = AtomicBoolean()
    private val localServiceEndsReleased = AtomicBoolean()

    val outputWrite: ParcelFileDescriptor get() = output[1]
    val cancellationRead: ParcelFileDescriptor get() = cancellation[0]

    fun readOutput(checkActive: () -> Unit): String {
        val source = ParcelFileDescriptor.AutoCloseInputStream(output[0])
        val waiting = StructPollfd().apply {
            fd = output[0].fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        return object : InputStream() {
            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
            }

            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (length == 0) return 0
                while (true) {
                    checkActive()
                    if (closed.get()) throw IOException("Shizuku output pipe is closed")
                    Os.poll(arrayOf(waiting), 100)
                    checkActive()
                    if (closed.get()) throw IOException("Shizuku output pipe is closed")
                    val events = waiting.revents.toInt()
                    if (events and (OsConstants.POLLERR or OsConstants.POLLNVAL) != 0) {
                        throw IOException("Shizuku output pipe is unavailable")
                    }
                    if (events and (OsConstants.POLLIN or OsConstants.POLLHUP) != 0) {
                        return source.read(bytes, offset, length)
                    }
                }
            }

            override fun close() { source.close() }
        }.use { readShizukuPluginOutput(it, checkActive) }
    }

    fun releaseLocalServiceEnds() {
        if (!localServiceEndsReleased.compareAndSet(false, true)) return
        runCatching { outputWrite.close() }
        runCatching { cancellationRead.close() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { cancellation[1].close() }
        runCatching { output[0].close() }
        releaseLocalServiceEnds()
    }
}
