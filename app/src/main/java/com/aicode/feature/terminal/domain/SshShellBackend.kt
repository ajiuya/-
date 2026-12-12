package com.aicode.feature.terminal.domain

import com.aicode.core.util.FileLogger
import com.termux.terminal.SessionBackend
import com.termux.terminal.TerminalSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import net.schmizz.sshj.connection.channel.Channel
import net.schmizz.sshj.connection.channel.direct.Session
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

private const val TAG = "SshShellBackend"
private const val CLOSE_TIMEOUT_MS = 5_000L

internal class SshChannelCloser(val channel: Channel) {
    private val started = AtomicBoolean()
    private val closed = FutureTask<Unit> {
        channel.close()
        channel.join(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        check(!channel.isOpen) { "SSH terminal channel remained open" }
    }

    fun close() {
        if (started.compareAndSet(false, true)) {
            Thread(closed, "SshShellClose").apply { isDaemon = true }.start()
        }
    }

    suspend fun closeAndJoin(terminal: TerminalSession?, timeoutMillis: Long = CLOSE_TIMEOUT_MS) {
        require(timeoutMillis > 0)
        close()
        runInterruptible(Dispatchers.IO) {
            try {
                closed.get(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (failure: ExecutionException) {
                throw IllegalStateException("SSH terminal channel closure was not confirmed", failure.cause)
            } catch (failure: TimeoutException) {
                throw IllegalStateException("SSH terminal channel close timed out", failure)
            }
            if (terminal != null) {
                check(terminal.awaitIoThreads(timeoutMillis) && !terminal.isRunning) {
                    "SSH terminal I/O threads did not stop"
                }
            }
        }
    }
}

class SshShellBackend(private val shell: Session.Shell) : SessionBackend {
    internal val closer = SshChannelCloser(shell)
    private val resizeExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "SshShellResize") }

    override fun getInputStream(): InputStream = shell.inputStream

    override fun getOutputStream(): OutputStream = shell.outputStream

    @Synchronized
    override fun resize(columns: Int, rows: Int) {
        if (resizeExecutor.isShutdown) return
        resizeExecutor.execute {
            runCatching { shell.changeWindowDimensions(columns, rows, 0, 0) }
                .onFailure { FileLogger.w(TAG, "PTY resize 失败 ${columns}x${rows}", it) }
        }
    }

    override fun waitForExit(): Int = runCatching {
        shell.join()
        0
    }.getOrElse {
        FileLogger.w(TAG, "shell.join 异常", it)
        0
    }

    @Synchronized
    override fun close() {
        resizeExecutor.shutdownNow()
        closer.close()
    }
}
