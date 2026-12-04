package com.aicode.feature.agent.domain.shizuku

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ShizukuPluginCommandTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun realMergedProcessPreservesLargeUtf8MiddleCrLfNoFinalNewlineAndNonzeroExit() {
        val expected = "首\r\n" + "字😀".repeat(40_000) + "MIDDLE-UNCHANGED\r\n" + "尾".repeat(30_000)
        val file = temporary.newFile().apply { writeText(expected, Charsets.UTF_8) }
        val output = ByteArrayOutputStream()
        val cancelled = AtomicBoolean()
        val result = ShizukuPluginCommand(
            { ProcessBuilder("sh", "-c", "cat '${file.path}'; printf 'stderr-tail' >&2; exit 7").redirectErrorStream(true).start() },
            output, Closeable { cancelled.set(true) }, { wait -> Thread.sleep(wait.toLong()); false }
        ).execute(5_000)
        assertEquals(ShizukuPluginExit(7, true), result)
        assertArrayEquals((expected + "stderr-tail").toByteArray(Charsets.UTF_8), output.toByteArray())
        assertTrue(cancelled.get())
    }

    @Test fun cancellationEofStopsSilentProcessAndClosesAllOwnedStreams() {
        val input = BlockingInput()
        val process = FakeProcess(input, false)
        val output = TrackingOutput()
        val cancelled = AtomicBoolean()
        val result = ShizukuPluginCommand({ process }, output, Closeable { cancelled.set(true) }, {
            input.entered.await(it.toLong(), TimeUnit.MILLISECONDS)
        }).execute(5_000)
        assertEquals(ShizukuPluginExit(ShizukuPluginCommand.EXIT_CANCELLED, false), result)
        assertTrue(process.destroyed.get())
        assertTrue(input.closed.get())
        assertTrue(output.closed.get())
        assertTrue(cancelled.get())
    }

    @Test fun cancellationBeforeDispatchDoesNotCreateAProcess() {
        var started = false
        val output = TrackingOutput()
        val result = ShizukuPluginCommand({ started = true; error("must not start") }, output, Closeable {}, { true }).execute(5_000)
        assertEquals(ShizukuPluginExit(ShizukuPluginCommand.EXIT_CANCELLED, false), result)
        assertFalse(started)
        assertTrue(output.closed.get())
    }

    @Test fun serviceReadFailureCannotReportCompleteOutputEvenAfterProcessExit() {
        val source = object : InputStream() { override fun read(): Int = throw IOException("read failed") }
        val process = FakeProcess(source, true)
        val result = ShizukuPluginCommand({ process }, TrackingOutput(), Closeable {}, { wait -> Thread.sleep(wait.toLong()); false }).execute(5_000)
        assertEquals(ShizukuPluginExit(ShizukuPluginCommand.EXIT_FAILURE, false), result)
        assertTrue(process.destroyed.get())
    }

    @Test fun appReadEndClosedAbortsServiceInsteadOfReturningCompleteOutput() {
        val process = FakeProcess(ByteArrayInputStream(ByteArray(100_000)), false)
        val output = object : OutputStream() { override fun write(value: Int) { throw IOException("reader closed") } }
        val result = ShizukuPluginCommand({ process }, output, Closeable {}, { wait -> Thread.sleep(wait.toLong()); false }).execute(5_000)
        assertEquals(ShizukuPluginExit(ShizukuPluginCommand.EXIT_FAILURE, false), result)
        assertTrue(process.destroyed.get())
    }

    @Test fun outputCloseFailureCannotReportCompleteEvenAfterProcessExit() {
        val process = FakeProcess(ByteArrayInputStream("output".toByteArray()), true)
        val output = object : ByteArrayOutputStream() {
            override fun close() { throw IOException("output close failed") }
        }
        val result = ShizukuPluginCommand({ process }, output, Closeable {}, { wait -> Thread.sleep(wait.toLong()); false }).execute(5_000)
        assertEquals(ShizukuPluginExit(ShizukuPluginCommand.EXIT_FAILURE, false), result)
    }

    @Test fun processExitObservedAfterDeadlineCannotBeReportedAsComplete() {
        val exited = AtomicBoolean()
        val process = object : FakeProcess(ByteArrayInputStream("output".toByteArray()), false) {
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = exited.get()
        }
        val result = ShizukuPluginCommand({ process }, TrackingOutput(), Closeable {}, { wait ->
            if (wait > 0) { Thread.sleep(1_100); exited.set(true) }
            false
        }).execute(1_000)
        assertEquals(ShizukuPluginExit(ShizukuPluginCommand.EXIT_TIMEOUT, false), result)
    }

    @Test fun finishedProcessWithOpenOutputPipeReturnsIncompleteAfterBoundedDrain() {
        val source = BlockingInput()
        val process = FakeProcess(source, true)
        val result = ShizukuPluginCommand({ process }, TrackingOutput(), Closeable {}, { wait -> Thread.sleep(wait.toLong()); false }, 50).execute(5_000)
        assertEquals(ShizukuPluginExit(ShizukuPluginCommand.EXIT_DRAIN_INCOMPLETE, false), result)
        assertTrue(source.closed.get())
    }

    @Test fun timeoutNeverReturnsCompleteEvenWhenOutputReachedEof() {
        val process = FakeProcess(ByteArrayInputStream("partial".toByteArray()), false)
        val result = ShizukuPluginCommand({ process }, TrackingOutput(), Closeable {}, { wait -> Thread.sleep(wait.toLong()); false }).execute(1_000)
        assertEquals(ShizukuPluginExit(ShizukuPluginCommand.EXIT_TIMEOUT, false), result)
        assertTrue(process.destroyed.get())
    }

    @Test fun cleanupCannotWaitForeverForAnUncooperativeProcess() {
        val release = CountDownLatch(1)
        val process = object : FakeProcess(ByteArrayInputStream(byteArrayOf()), false) {
            override fun destroy() { release.await(3, TimeUnit.SECONDS) }
        }
        val start = System.nanoTime()
        var started = false
        try {
            val result = ShizukuPluginCommand({ started = true; process }, TrackingOutput(), Closeable {}, { started }, 50).execute(5_000)
            assertFalse(result.drainComplete)
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 1_000)
        } finally { release.countDown() }
    }

    private class TrackingOutput : ByteArrayOutputStream() {
        val closed = AtomicBoolean()
        override fun close() { closed.set(true) }
    }

    private class BlockingInput : InputStream() {
        val entered = CountDownLatch(1)
        val closed = AtomicBoolean()
        private val release = CountDownLatch(1)
        override fun read(): Int {
            entered.countDown()
            check(release.await(3, TimeUnit.SECONDS)) { "input was not closed" }
            return -1
        }
        override fun close() { closed.set(true); release.countDown() }
    }

    private open class FakeProcess(private val source: InputStream, private val finished: Boolean) : Process() {
        val destroyed = AtomicBoolean()
        override fun getInputStream(): InputStream = source
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun waitFor(): Int = if (finished) 7 else error("use timed wait")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = finished || destroyed.get()
        override fun exitValue(): Int = 7
        override fun isAlive(): Boolean = !finished && !destroyed.get()
        override fun destroy() { destroyed.set(true); source.close() }
        override fun destroyForcibly(): Process { destroy(); return this }
    }
}
