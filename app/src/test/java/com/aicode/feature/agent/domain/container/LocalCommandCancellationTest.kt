package com.aicode.feature.agent.domain.container

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class LocalCommandCancellationTest {
    @Test
    fun cancellationCallerDoesNotWaitForBlockedDestroyAndInputClosesAfterDestroyReturns() = runBlocking {
        val process = BlockingDestroyProcess()
        val owner = Job()
        val hook = owner.terminateCommandOnCancellation(process)
        val cancelReturned = CompletableDeferred<Unit>()
        val call = launch(Dispatchers.IO) {
            try { owner.cancel(CancellationException("fixture cancellation")) }
            finally { cancelReturned.complete(Unit) }
        }
        try {
            withTimeout(3_000) { cancelReturned.await(); process.destroyEntered.await() }
            assertEquals(1L, process.release.count)
            assertFalse(process.inputClosed.isCompleted)
            owner.cancel()
            process.release.countDown()
            withTimeout(3_000) { process.inputClosed.await(); owner.join() }
            assertEquals(1, process.destroyCalls.get())
        } finally {
            process.release.countDown()
            owner.cancel()
            withContext(NonCancellable) {
                withTimeout(3_000) { call.cancelAndJoin(); owner.join(); process.inputClosed.await() }
            }
            hook.dispose()
        }
    }

    @Test
    fun cancellationReleasesARealShellIdleReadAndAwaitsActualProcessAndPipeCleanup() = runBlocking {
        assumeTrue("This regression requires a local POSIX shell", File("/bin/sh").canExecute())
        val process = ProcessBuilder("/bin/sh", "-c", "echo ready; exec sleep 60")
            .redirectErrorStream(true)
            .start()
        val ready = CompletableDeferred<Unit>()
        val idleRead = CompletableDeferred<Unit>()
        val inputClosed = CompletableDeferred<Unit>()
        val forciblyDestroyed = CompletableDeferred<Unit>()
        val observed = CompletableDeferred<Throwable?>()
        val tracked = object : Process() {
            private val input = object : InputStream() {
                override fun read(): Int = process.inputStream.read()
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                    process.inputStream.read(bytes, offset, length)
                override fun close() {
                    process.inputStream.close()
                    inputClosed.complete(Unit)
                }
            }
            override fun getInputStream(): InputStream = input
            override fun getErrorStream(): InputStream = process.errorStream
            override fun getOutputStream() = process.outputStream
            override fun waitFor(): Int = process.waitFor()
            override fun exitValue(): Int = process.exitValue()
            override fun isAlive(): Boolean = process.isAlive
            override fun destroy() { process.destroy() }
            override fun destroyForcibly(): Process {
                process.destroyForcibly()
                forciblyDestroyed.complete(Unit)
                return this
            }
        }
        val cause = SyntheticCancellation("cancel real idle read")
        val call = launch(Dispatchers.IO) {
            val hook = currentCoroutineContext().job.terminateCommandOnCancellation(tracked)
            try {
                observed.complete(runCatching {
                    val line = runInterruptible {
                        buildString {
                            while (true) {
                                val next = tracked.inputStream.read()
                                check(next >= 0) { "shell exited before ready" }
                                if (next == '\n'.code) break
                                append(next.toChar())
                            }
                        }
                    }
                    assertEquals("ready", line)
                    ready.complete(Unit)
                    runInterruptible {
                        idleRead.complete(Unit)
                        tracked.inputStream.read()
                    }
                }.exceptionOrNull())
            } finally {
                hook.dispose()
            }
        }
        try {
            withTimeout(3_000) { ready.await(); idleRead.await() }
            assertTrue(process.isAlive)
            call.cancel(cause)
            withTimeout(3_000) {
                call.join()
                forciblyDestroyed.await()
                inputClosed.await()
            }
            assertSame(cause, withTimeout(3_000) { observed.await() })
            assertTrue(withContext(Dispatchers.IO) { process.waitFor(3, TimeUnit.SECONDS) })
            assertFalse(process.isAlive)
        } finally {
            process.destroyForcibly()
            withContext(NonCancellable + Dispatchers.IO) {
                check(process.waitFor(3, TimeUnit.SECONDS)) { "fixture child process survived cleanup" }
                runCatching { process.inputStream.close() }
                runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
                withTimeout(3_000) { call.cancelAndJoin() }
            }
        }
    }

    private class SyntheticCancellation(message: String) : CancellationException(message) {
        private val fixtureIdentity = Any()
    }

    private class BlockingDestroyProcess : Process() {
        val destroyEntered = CompletableDeferred<Unit>()
        val inputClosed = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val destroyCalls = AtomicInteger()
        private val input = object : ByteArrayInputStream(byteArrayOf()) {
            override fun close() { inputClosed.complete(Unit) }
        }
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun destroyForcibly(): Process {
            destroyCalls.incrementAndGet()
            destroyEntered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS)) { "blocked destroy was not released" }
            return this
        }
    }
}
