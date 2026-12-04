package com.aicode.feature.agent.domain.container

import java.io.ByteArrayInputStream
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandOutputChunksTest {
    @Test fun preservesLargeUtf8MiddleCrLfAndMissingFinalNewlineAcrossByteBoundaries() {
        val expected = "头\r\n" + "甲😀乙".repeat(24_000) + "中段不能丢\r\n" + "尾".repeat(24_000)
        val input = object : ByteArrayInputStream(expected.toByteArray(Charsets.UTF_8)) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = super.read(bytes, offset, minOf(length, 7))
        }
        val output = StringBuilder()
        readCommandOutputChunks(input, output::append)
        assertEquals(expected, output.toString())
        assertTrue(output.contains("中段不能丢\r\n"))
        assertFalse(output.endsWith("\n"))
    }

    @Test fun doesNotSplitSurrogatePairsBetweenChunksFromDifferentStreams() {
        val expected = "x".repeat(8191) + "😀" + "y".repeat(70_000)
        val chunks = mutableListOf<String>()
        readCommandOutputChunks(ByteArrayInputStream(expected.toByteArray()), chunks::add)
        assertEquals(expected, chunks.joinToString(""))
        assertTrue(chunks.none { it.first().isLowSurrogate() || it.last().isHighSurrogate() })
    }

    @Test fun exactEngineLimitIsCompleteAndOverflowRemainsExplicitlyMarked() {
        for (extra in listOf(0, 1)) {
            val output = BoundedOutput.hardCapped(MAX_UNBOUNDED_CHARS)
            readCommandOutputChunks(ByteArrayInputStream(ByteArray(MAX_UNBOUNDED_CHARS + extra) { 'x'.code.toByte() }), output::append)
            assertEquals(extra == 1, output.truncated)
            if (extra == 0) assertEquals(MAX_UNBOUNDED_CHARS, output.build().length)
            else assertTrue(output.build().contains("输出过长"))
        }
    }

    @Test fun readFailureClosesInputInsteadOfReturningPartialText() {
        var closed = false
        val failure = IOException("synthetic read failure")
        val input = object : ByteArrayInputStream("prefix".toByteArray()) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                if (available() == 0) throw failure
                return super.read(bytes, offset, length)
            }
            override fun close() { closed = true }
        }
        val observed = runCatching { readCommandOutputChunks(input) {} }.exceptionOrNull()
        assertEquals(failure, observed)
        assertTrue(closed)
    }
}
