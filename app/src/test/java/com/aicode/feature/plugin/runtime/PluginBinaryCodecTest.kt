package com.aicode.feature.plugin.runtime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class PluginBinaryCodecTest {
    private fun bytes(frame: BinaryFrame) = ByteArrayOutputStream().also { PluginBinaryCodec.writeFrame(it, frame) }.toByteArray()
    private fun failure(block: () -> Unit): String = try { block(); error("Expected invalid frame") }
        catch (error: PluginProcessException) { error.code }

    @Test fun sdkGoldenHeaderHasVersionTypeUnsignedIdAndBigEndianLengths() {
        val raw = bytes(BinaryFrame(BinaryFrameType.REQ, 0x80000001u, "{}".toByteArray(), byteArrayOf(0x7f)))
        assertArrayEquals(byteArrayOf(0x41, 0x43, 1, 1, 0x80.toByte(), 0, 0, 1, 0, 0, 0, 2, 0, 0, 0, 1, 0x7b, 0x7d, 0x7f), raw)
        assertEquals(0x80000001u, PluginBinaryCodec.readFrame(raw.inputStream())?.streamId)
    }

    @Test fun everyFrameTypeRoundTripsFragmentedMetadataAndRawPayload() {
        for (type in BinaryFrameType.entries) {
            val expected = BinaryFrame(type, UInt.MAX_VALUE, "{\"value\":\"汉字é\"}".toByteArray(), byteArrayOf(0, -1, 10))
            val input = object : ByteArrayInputStream(bytes(expected)) {
                override fun read(bytes: ByteArray, offset: Int, length: Int) = super.read(bytes, offset, minOf(length, 1))
            }
            assertEquals(expected, PluginBinaryCodec.readFrame(input))
            assertNull(PluginBinaryCodec.readFrame(input))
        }
    }

    @Test fun cleanBoundaryEofDiffersFromEveryPartialFrameEof() {
        assertNull(PluginBinaryCodec.readFrame(ByteArrayInputStream(ByteArray(0))))
        val encoded = bytes(BinaryFrame(BinaryFrameType.RESP, 1u, "{\"result\":1}".toByteArray(), byteArrayOf(1, 2, 3)))
        for (length in 1 until encoded.size) {
            assertEquals("prefix=$length", "PLUGIN_IPC_TRUNCATED", failure {
                PluginBinaryCodec.readFrame(encoded.copyOf(length).inputStream())
            })
        }
    }

    @Test fun invalidMagicVersionAndTypeFailBeforeBodyRead() {
        val valid = bytes(BinaryFrame(BinaryFrameType.PONG, 0u))
        for (index in listOf(0, 2, 3)) {
            val changed = valid.copyOf().also { it[index] = 0 }
            assertEquals("PLUGIN_IPC_INVALID", failure { PluginBinaryCodec.readFrame(changed.inputStream()) })
        }
    }

    @Test fun unsignedAndOversizedLengthsAreRejectedWithoutAllocatingOrReadingBodies() {
        for ((meta, payload) in listOf(-1 to 0, 0 to -1, (PluginBinaryCodec.MAX_META_BYTES + 1) to 0,
            0 to (PluginBinaryCodec.MAX_PAYLOAD_BYTES + 1))) {
            val header = ByteBuffer.allocate(16).putShort(0x4143).put(1).put(2).putInt(1).putInt(meta).putInt(payload).array()
            var reads = 0
            val input = object : ByteArrayInputStream(header) {
                override fun read(bytes: ByteArray, offset: Int, length: Int): Int { reads++; return super.read(bytes, offset, length) }
            }
            assertEquals("PLUGIN_OUTPUT_LIMIT", failure { PluginBinaryCodec.readFrame(input) })
            assertEquals(2, reads)
        }
    }

    @Test fun metadataRejectsMalformedUtf8DuplicatesArraysNullAndTruncatedJson() {
        for (raw in listOf(byteArrayOf(0xc3.toByte(), 0x28), "{\"a\":1,\"a\":2}".toByteArray(), "[]".toByteArray(),
            "null".toByteArray(), "{".toByteArray())) {
            assertEquals("PLUGIN_IPC_INVALID", failure { PluginBinaryCodec.decodeMeta(raw) })
        }
    }

    @Test fun zeroProgressInHeaderOrBodyFailsImmediately() {
        val stalled = object : InputStream() {
            override fun read() = 0
            override fun read(bytes: ByteArray, offset: Int, length: Int) = 0
        }
        assertEquals("PLUGIN_STREAM_STALLED", failure { PluginBinaryCodec.readFrame(stalled) })
        val header = bytes(BinaryFrame(BinaryFrameType.REQ, 1u, "{}".toByteArray())).copyOf(16)
        val bodyStalled = object : ByteArrayInputStream(header) {
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int = if (available() == 0) 0 else super.read(bytes, offset, length)
        }
        assertEquals("PLUGIN_STREAM_STALLED", failure { PluginBinaryCodec.readFrame(bodyStalled) })
    }

    @Test fun cumulativeAndPerFrameBudgetsFailBeforeBodyAllocation() {
        val encoded = bytes(BinaryFrame(BinaryFrameType.RESP, 1u, "{}".toByteArray(), byteArrayOf(1)))
        val budget = PluginOutputBudget(encoded.size.toLong() - 1)
        assertEquals("PLUGIN_OUTPUT_LIMIT", failure {
            PluginBinaryCodec.readFrame(encoded.inputStream(), onBytes = budget::consume, beforeBody = budget::checkAvailable)
        })
        var started = 0
        PluginBinaryCodec.readFrame(encoded.inputStream(), onStart = { started++ })
        assertEquals(1, started)
    }
}
