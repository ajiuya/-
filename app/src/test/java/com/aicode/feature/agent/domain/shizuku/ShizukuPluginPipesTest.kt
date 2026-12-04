package com.aicode.feature.agent.domain.shizuku

import android.os.ParcelFileDescriptor
import com.aicode.feature.agent.domain.container.MAX_UNBOUNDED_CHARS
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ShizukuPluginPipesTest {
    @After fun release() { unmockkAll() }

    @Test fun outputReaderPreservesLargeUtf8CrLfLongLineAndNoLfTail() {
        val expected = "首\r\n" + "字😀".repeat(40_000) + "中段原样\r\n" + "尾".repeat(30_000)
        assertEquals(expected, readShizukuPluginOutput(ByteArrayInputStream(expected.toByteArray(Charsets.UTF_8))) {})
    }

    @Test fun exactOutputLimitIsCompleteAndOneMoreCharacterThrowsExplicitLimitError() {
        val exact = ByteArray(MAX_UNBOUNDED_CHARS) { 'a'.code.toByte() }
        assertEquals(MAX_UNBOUNDED_CHARS, readShizukuPluginOutput(ByteArrayInputStream(exact)) {}.length)
        val failure = runCatching {
            readShizukuPluginOutput(ByteArrayInputStream(exact + 'a'.code.toByte())) {}
        }.exceptionOrNull()
        assertTrue(failure is ShizukuOutputTooLargeException)
    }

    @Test fun outputReaderCancellationCannotReturnPartialTextAndClosesInput() {
        var closed = false
        val input = object : ByteArrayInputStream("partial".toByteArray()) {
            override fun close() { closed = true }
        }
        val cancelled = CancellationException("test cancellation")
        assertSame(cancelled, runCatching { readShizukuPluginOutput(input) { throw cancelled } }.exceptionOrNull())
        assertTrue(closed)
    }

    @Test fun localServiceEndsAndRemainingEndsAreClosedOnceEvenAfterRepeatedCancellation() {
        mockkStatic(ParcelFileDescriptor::class)
        val fds = List(4) { mockk<ParcelFileDescriptor>(relaxed = true) }
        every { ParcelFileDescriptor.createPipe() } returnsMany listOf(arrayOf(fds[0], fds[1]), arrayOf(fds[2], fds[3]))
        val pipes = ShizukuPluginPipes()
        assertSame(fds[1], pipes.outputWrite)
        assertSame(fds[2], pipes.cancellationRead)
        pipes.releaseLocalServiceEnds()
        verify(exactly = 0) { fds[0].close() }
        verify(exactly = 0) { fds[3].close() }
        pipes.close()
        pipes.close()
        pipes.releaseLocalServiceEnds()
        fds.forEach { fd -> verify(exactly = 1) { fd.close() } }
    }

    @Test fun cancellationPipeCreationFailureStillClosesTheOutputPair() {
        mockkStatic(ParcelFileDescriptor::class)
        val fds = List(2) { mockk<ParcelFileDescriptor>(relaxed = true) }
        val failure = IOException("second pipe failed")
        var created = false
        every { ParcelFileDescriptor.createPipe() } answers {
            if (created) throw failure
            created = true
            arrayOf(fds[0], fds[1])
        }
        assertSame(failure, runCatching { ShizukuPluginPipes() }.exceptionOrNull())
        fds.forEach { fd -> verify(exactly = 1) { fd.close() } }
    }
}
