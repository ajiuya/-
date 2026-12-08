package com.aicode.feature.agent.domain.container.chroot

import java.io.ByteArrayInputStream
import java.net.ProtocolException
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChrootControlChannelTest {
    private fun rejects(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected invalid control input")
        } catch (_: IllegalArgumentException) {
        } catch (_: ProtocolException) {
        }
    }

    @Test
    fun abstractNameIsDerivedOnlyFromOneFrozenNonzeroToken() {
        val token = ByteArray(32) { (it + 1).toByte() }
        val name = ChrootControlChannel.nameFor(token)
        assertEquals("ajiu-chroot-control-0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20", name)
        assertTrue(name.length < 108)
        rejects { ChrootControlChannel.nameFor(ByteArray(32)) }
        rejects { ChrootControlChannel.nameFor(ByteArray(31) { 1 }) }
    }

    @Test
    fun goHeartbeatStopResizeAndSignalMatchNativeWire() {
        for (type in listOf(ChrootFrameType.GO, ChrootFrameType.HEARTBEAT, ChrootFrameType.STOP)) {
            val bytes = ChrootControlChannel.encodeControl(type, byteArrayOf())
            assertEquals(12, bytes.size)
            assertEquals(type, checkNotNull(ChrootWireProtocol.read(ByteArrayInputStream(bytes))).type)
        }
        val size = ChrootWireProtocol.resize(100, 40)
        val bytes = ChrootControlChannel.encodeControl(ChrootFrameType.RESIZE, size)
        assertEquals(16, bytes.size)
        assertArrayEquals(size, checkNotNull(ChrootWireProtocol.read(ByteArrayInputStream(bytes))).body)
        for (signal in listOf(1, 2, 15)) {
            assertEquals(13, ChrootControlChannel.encodeControl(ChrootFrameType.SIGNAL, byteArrayOf(signal.toByte())).size)
        }
    }

    @Test
    fun onlyReviewedFileViewControlEncodesOneDecisionForTheExactReviewId() {
        val id = 0x0102030405060708L
        for (allowOnce in listOf(false, true)) {
            val choice: Byte = if (allowOnce) 1 else 0
            val body = ByteBuffer.allocate(9).putLong(id).put(choice).array()
            rejects { ChrootControlChannel.encodeControl(ChrootFrameType.WRITE_DECISION, body) }
            val bytes = ChrootControlChannel.encodeControl(ChrootFrameType.WRITE_DECISION, body, reviewedFileView = true)
            assertEquals(21, bytes.size)
            val input = bytes.inputStream()
            val frame = checkNotNull(ChrootWireProtocol.read(input))
            assertEquals(ChrootFrameType.WRITE_DECISION, frame.type)
            assertEquals(9, frame.type.wire)
            assertArrayEquals(body, frame.body)
            assertEquals(allowOnce, ChrootWireProtocol.writeDecision(frame.body, expectedId = id).allowOnce)
            assertNull(ChrootWireProtocol.read(input))
        }
    }

    @Test
    fun controlConnectionRejectsAValidHelperReviewAndMalformedDecisions() {
        val path = "/fixture/file".toByteArray(Charsets.US_ASCII)
        val review = ByteBuffer.allocate(21 + path.size).putLong(1).put(1).putLong(8).putInt(4).put(path).array()
        assertEquals(135, ChrootFrameType.WRITE_REVIEW.wire)
        for (reviewed in listOf(false, true)) {
            rejects { ChrootControlChannel.encodeControl(ChrootFrameType.WRITE_REVIEW, review, reviewedFileView = reviewed) }
        }
        for (invalid in listOf(ByteArray(8), ByteArray(10), ByteBuffer.allocate(9).putLong(0).put(1).array(),
            ByteBuffer.allocate(9).putLong(1).put(2).array())) {
            rejects { ChrootControlChannel.encodeControl(ChrootFrameType.WRITE_DECISION, invalid, reviewedFileView = true) }
        }
    }

    @Test
    fun controlConnectionCannotSendLaunchBusinessDataOrNativeResults() {
        for (type in listOf(ChrootFrameType.LAUNCH, ChrootFrameType.STDIN, ChrootFrameType.STDIN_EOF,
                            ChrootFrameType.READY, ChrootFrameType.STDOUT, ChrootFrameType.STDERR,
                            ChrootFrameType.EXIT, ChrootFrameType.CLEANUP, ChrootFrameType.ERROR)) {
            rejects { ChrootControlChannel.encodeControl(type, byteArrayOf()) }
        }
    }

    @Test
    fun malformedSignalsResizeAndUnexpectedControlBodiesAreRejected() {
        for (signal in listOf(0, 3, 9, 19, 64, -1)) {
            rejects { ChrootControlChannel.encodeControl(ChrootFrameType.SIGNAL, byteArrayOf(signal.toByte())) }
        }
        rejects { ChrootControlChannel.encodeControl(ChrootFrameType.SIGNAL, byteArrayOf()) }
        rejects { ChrootControlChannel.encodeControl(ChrootFrameType.RESIZE, byteArrayOf(0, 0, 0, 40)) }
        rejects { ChrootControlChannel.encodeControl(ChrootFrameType.RESIZE, byteArrayOf(32, 0, 0, 40)) }
        rejects { ChrootControlChannel.encodeControl(ChrootFrameType.GO, byteArrayOf(1)) }
    }
}
