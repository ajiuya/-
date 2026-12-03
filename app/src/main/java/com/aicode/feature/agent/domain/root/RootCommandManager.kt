package com.aicode.feature.agent.domain.root

import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

@Singleton
class RootCommandManager internal constructor(
    private val authority: RootAuthorityCoordinator,
    private val rootProcessFactory: RootProcessFactory,
    private val scope: CoroutineScope,
    private val processDispatcher: CoroutineDispatcher
) {
    @Inject
    constructor(
        authority: RootAuthorityCoordinator,
        rootProcessFactory: RootProcessFactory
    ) : this(
        authority,
        rootProcessFactory,
        CoroutineScope(SupervisorJob() + Dispatchers.IO),
        Dispatchers.IO
    )

    companion object {
        const val EXIT_FAILURE = -1
        const val EXIT_DISABLED = -2
        const val EXIT_APPROVAL_REQUIRED = -3
        const val EXIT_PERMISSION_UNAVAILABLE = -4
        const val EXIT_TIMEOUT = -1000
        const val EXIT_INTERRUPTED = -1001
        const val MAX_OUTPUT_CHARS = 24_000
        const val MAX_TIMEOUT_MS = 1_800_000L
        private const val POLL_INTERVAL_MS = 10L
    }

    private data class Permit(
        val sessionId: String,
        val command: String,
        val generation: Long,
        val authorityId: String
    )

    private class ManagedCommand(val permit: Permit) {
        var process: Process? = null
        var continuation: CancellableContinuation<RootCommandResult>? = null
        var worker: Job? = null
        @Volatile var result: RootCommandResult? = null
    }

    private val permits = mutableMapOf<String, Permit>()
    private val active = mutableSetOf<ManagedCommand>()

    init {
        authority.registerRevocation(onRevoke = ::revokeAllLocked)
    }

    val accessState get() = authority.accessState

    suspend fun accessSnapshot(): RootAccessState = authority.accessSnapshot()

    suspend fun setEnabled(enabled: Boolean) = authority.setEnabled(enabled)

    suspend fun authorize(
        sessionId: String,
        command: String,
        expectedGeneration: Long,
        expectedAuthorityId: String
    ): String? {
        if (sessionId.isBlank() || command.isBlank() || !accessSnapshot().enabled) return null
        return authority.withCurrent(expectedAuthorityId, expectedGeneration) {
            UUID.randomUUID().toString().also {
                permits[it] = Permit(sessionId, command, expectedGeneration, expectedAuthorityId)
            }
        }
    }

    fun revokePermit(permitId: String) {
        authority.withLock { permits.remove(permitId) }
    }

    fun revokeSessionPermits(sessionId: String) {
        authority.withLock { permits.entries.removeAll { it.value.sessionId == sessionId } }
    }

    suspend fun execute(
        command: String,
        timeoutMs: Long,
        sessionId: String,
        permitId: String?
    ): RootCommandResult {
        accessSnapshot()
        var rejection = EXIT_APPROVAL_REQUIRED
        val execution = authority.withLock { current ->
            val permit = permitId?.let { permits.remove(it) }
            if (!current.enabled) {
                rejection = EXIT_DISABLED
                null
            } else if (permit == null || permit.sessionId != sessionId || permit.command != command ||
                permit.generation != current.generation || current.authorityId.isBlank() ||
                permit.authorityId != current.authorityId
            ) {
                null
            } else {
                ManagedCommand(permit).also { active.add(it) }
            }
        } ?: return RootCommandResult("", rejection)
        return try {
            withTimeout(timeoutMs.coerceIn(1L, MAX_TIMEOUT_MS)) {
                suspendCancellableCoroutine { continuation ->
                    continuation.invokeOnCancellation { cause ->
                        finish(
                            execution,
                            RootCommandResult("", if (cause is TimeoutCancellationException) EXIT_TIMEOUT else EXIT_INTERRUPTED)
                        )
                    }
                    authority.withLock {
                        val result = execution.result
                        if (result != null) {
                            continuation.resume(result)
                        } else {
                            execution.continuation = continuation
                            val worker = scope.launch(processDispatcher, start = CoroutineStart.LAZY) {
                                runCommand(execution)
                            }
                            execution.worker = worker
                            worker.invokeOnCompletion { cause ->
                                if (cause != null) finish(execution, RootCommandResult("", EXIT_INTERRUPTED))
                            }
                            worker.start()
                        }
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            finish(execution, RootCommandResult("", EXIT_TIMEOUT))
            currentCoroutineContext().ensureActive()
            RootCommandResult("", EXIT_TIMEOUT)
        } catch (e: CancellationException) {
            finish(execution, RootCommandResult("", EXIT_INTERRUPTED))
            throw e
        }
    }

    private suspend fun runCommand(execution: ManagedCommand) {
        try {
            val process = authority.withCurrent(execution.permit.authorityId, execution.permit.generation) {
                if (execution.result != null) {
                    null
                } else {
                    rootProcessFactory.create(execution.permit.command).also {
                        execution.process = it
                        authority.withLock {}
                    }
                }
            }
            if (process == null) {
                finish(execution, RootCommandResult("", EXIT_DISABLED))
                return
            }
            if (execution.result != null) return
            val output = CommandOutput()
            while (execution.result == null) {
                output.drain(process.inputStream)
                if (!process.isAlive) {
                    output.drain(process.inputStream, MAX_OUTPUT_CHARS * 4 + 4)
                    val text = output.build()
                    val exitCode = process.exitValue()
                    finish(execution, RootCommandResult(text, exitCode))
                    return
                }
                delay(POLL_INTERVAL_MS)
            }
        } catch (e: RootPermissionUnavailableException) {
            finish(execution, RootCommandResult("", EXIT_PERMISSION_UNAVAILABLE))
        } catch (e: CancellationException) {
            finish(execution, RootCommandResult("", EXIT_INTERRUPTED))
        } catch (e: Exception) {
            finish(execution, RootCommandResult("", EXIT_FAILURE))
        }
    }

    private fun revokeAllLocked() {
        permits.clear()
        active.toList().forEach { finish(it, RootCommandResult("", EXIT_INTERRUPTED)) }
    }

    private fun finish(execution: ManagedCommand, result: RootCommandResult) {
        authority.withLock {
            if (execution.result != null) return@withLock
            execution.result = result
            active.remove(execution)
            execution.process?.let { runCatching { rootProcessFactory.destroy(it) } }
            execution.continuation?.resume(result)
            execution.worker?.cancel()
        }
    }

    private class CommandOutput {
        private val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE)
        private val bytes = ByteBuffer.allocate(4096)
        private val chars = CharBuffer.allocate(4096)
        private val text = StringBuilder()

        fun drain(input: InputStream, maxBytes: Int = 16_384) {
            // 不等待 EOF：脱离的子进程可能持有管道；关闭和取消不能依赖阻塞读取结束。
            var remaining = maxBytes
            while (remaining > 0) {
                val available = input.available()
                if (available <= 0) return
                val count = minOf(available, bytes.remaining(), remaining)
                val read = input.read(bytes.array(), bytes.position(), count)
                if (read <= 0) return
                bytes.position(bytes.position() + read)
                remaining -= read
                decode(false)
            }
        }

        fun build(): String {
            decode(true)
            return text.toString()
        }

        private fun decode(endOfInput: Boolean) {
            bytes.flip()
            do {
                chars.clear()
                val result = decoder.decode(bytes, chars, endOfInput)
                chars.flip()
                val count = minOf(chars.remaining(), MAX_OUTPUT_CHARS - text.length)
                text.append(chars, 0, count)
            } while (result.isOverflow)
            bytes.compact()
        }
    }
}
