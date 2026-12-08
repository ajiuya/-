package com.aicode.feature.agent.domain.container.chroot

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ProtocolException
import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChrootWireProtocolTest {
    private fun encoded(type: ChrootFrameType, body: ByteArray = byteArrayOf()): ByteArray =
        ByteArrayOutputStream().also { ChrootWireProtocol.write(it, type, body) }.toByteArray()

    private fun rejects(block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected invalid frame")
        } catch (_: ProtocolException) {
        }
    }

    @Test
    fun writesExactBigEndianNativeFrameHeader() {
        val bytes = encoded(ChrootFrameType.RESIZE, ChrootWireProtocol.resize(100, 40))
        assertArrayEquals(byteArrayOf(65, 74, 67, 82, 0, 1, 0, 5, 0, 0, 0, 4, 0, 100, 0, 40), bytes)
        val frame = checkNotNull(ChrootWireProtocol.read(ByteArrayInputStream(bytes)))
        assertEquals(ChrootFrameType.RESIZE, frame.type)
        assertArrayEquals(byteArrayOf(0, 100, 0, 40), frame.body)
    }

    @Test
    fun allHeaderFragmentsAndShortBodiesFailInsteadOfBecomingEof() {
        val bytes = encoded(ChrootFrameType.READY, ByteArray(32) { 1 })
        for (length in 1 until bytes.size) {
            rejects { ChrootWireProtocol.read(ByteArrayInputStream(bytes.copyOf(length))) }
        }
        assertNull(ChrootWireProtocol.read(ByteArrayInputStream(byteArrayOf())))
    }

    @Test
    fun oneByteAtATimeReadsRemainComplete() {
        val bytes = encoded(ChrootFrameType.STDOUT, "fixed output".toByteArray())
        val input = object : InputStream() {
            var offset = 0
            override fun read(): Int = if (offset < bytes.size) bytes[offset++].toInt() and 0xff else -1
            override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val byte = read()
                if (byte < 0) return -1
                buffer[off] = byte.toByte()
                return 1
            }
        }
        assertEquals("fixed output", checkNotNull(ChrootWireProtocol.read(input)).body.toString(Charsets.UTF_8))
        assertNull(ChrootWireProtocol.read(input))
    }

    @Test
    fun malformedVersionTypeAndOversizedLengthAreRejectedBeforeBodyRead() {
        val valid = encoded(ChrootFrameType.STOP)
        for (offset in listOf(0, 5, 7)) {
            val invalid = valid.copyOf()
            invalid[offset] = 99
            rejects { ChrootWireProtocol.read(ByteArrayInputStream(invalid)) }
        }
        for (length in listOf(-1, 1048577, 1)) {
            val invalid = valid.copyOf()
            ByteBuffer.wrap(invalid).putInt(8, length)
            rejects { ChrootWireProtocol.read(ByteArrayInputStream(invalid)) }
        }
        rejects { encoded(ChrootFrameType.STDIN, ByteArray(65537)) }
        rejects { encoded(ChrootFrameType.READY, ByteArray(31)) }
    }

    @Test
    fun stdoutAndStderrStaySeparateAcrossAdjacentFrames() {
        val output = ByteArrayOutputStream()
        ChrootWireProtocol.write(output, ChrootFrameType.STDOUT, "response".toByteArray())
        ChrootWireProtocol.write(output, ChrootFrameType.STDERR, "diagnostic".toByteArray())
        val input = ByteArrayInputStream(output.toByteArray())
        val first = checkNotNull(ChrootWireProtocol.read(input))
        val second = checkNotNull(ChrootWireProtocol.read(input))
        assertEquals(ChrootFrameType.STDOUT, first.type)
        assertEquals("response", first.body.toString(Charsets.UTF_8))
        assertEquals(ChrootFrameType.STDERR, second.type)
        assertEquals("diagnostic", second.body.toString(Charsets.UTF_8))
        assertNull(ChrootWireProtocol.read(input))
    }

    @Test
    fun successExitAndVerifiedCleanupAreIndependent() {
        val normal = ChrootWireProtocol.exit(ByteBuffer.allocate(8).putInt(0).putInt(37).array())
        assertEquals(37, normal.code)
        assertNull(normal.signal)
        assertEquals(37, normal.terminalStatus)
        assertEquals(ChrootCleanupResult.UNKNOWN, ChrootWireProtocol.cleanup(byteArrayOf(1)))
        assertEquals(ChrootCleanupResult.VERIFIED, ChrootWireProtocol.cleanup(byteArrayOf(0)))
        val signaled = ChrootWireProtocol.exit(ByteBuffer.allocate(8).putInt(1).putInt(9).array())
        assertNull(signaled.code)
        assertEquals(9, signaled.signal)
        assertEquals(-9, signaled.terminalStatus)
    }

    @Test
    fun invalidExitOrCleanupResultsAreNotAcceptedAsSuccess() {
        rejects { ChrootWireProtocol.exit(ByteArray(7)) }
        rejects { ChrootWireProtocol.exit(ByteBuffer.allocate(8).putInt(2).putInt(0).array()) }
        rejects { ChrootWireProtocol.exit(ByteBuffer.allocate(8).putInt(0).putInt(256).array()) }
        rejects { ChrootWireProtocol.exit(ByteBuffer.allocate(8).putInt(1).putInt(0).array()) }
        rejects { ChrootWireProtocol.cleanup(byteArrayOf(2)) }
        rejects { ChrootWireProtocol.cleanup(byteArrayOf()) }
    }

    @Test
    fun stopReasonUsesTheNativeIdAndFixedBigEndianFieldsWithoutChangingTaskOrCleanupStatus() {
        val body = ByteBuffer.allocate(16).putInt(5).putInt(15).putInt(4).putInt(1234).array()
        val bytes = encoded(ChrootFrameType.STOP_REASON, body)
        assertArrayEquals(byteArrayOf(65, 74, 67, 82, 0, 1, 0, -122, 0, 0, 0, 16), bytes.copyOf(12))
        val frame = checkNotNull(ChrootWireProtocol.read(ByteArrayInputStream(bytes)))
        assertEquals(ChrootFrameType.STOP_REASON, frame.type)
        assertEquals(ChrootNativeStopEvidence(ChrootNativeStopReason.HELPER_SIGNAL, 15, 4, 1234), ChrootWireProtocol.stopReason(frame.body))
        ChrootNativeStopReason.entries.forEach { reason ->
            assertEquals(ChrootNativeStopEvidence(reason, null, null, null),
                ChrootWireProtocol.stopReason(ByteBuffer.allocate(16).putInt(reason.id).putInt(0).putInt(0).putInt(0).array()))
        }
        assertEquals(ChrootNativeStopEvidence(ChrootNativeStopReason.SUPERVISION_ERROR, 2, 4095, Int.MAX_VALUE),
            ChrootWireProtocol.stopReason(ByteBuffer.allocate(16).putInt(12).putInt(2).putInt(4095).putInt(Int.MAX_VALUE).array()))
        assertEquals(ChrootCleanupResult.UNKNOWN, ChrootWireProtocol.cleanup(byteArrayOf(1)))
    }

    @Test
    fun malformedStopReasonLengthsIdsSignalsErrnoAndUnsignedOverflowAreRejected() {
        for (size in listOf(0, 15, 17, 1024)) {
            rejects { encoded(ChrootFrameType.STOP_REASON, ByteArray(size)) }
            rejects { ChrootWireProtocol.stopReason(ByteArray(size)) }
        }
        for ((reason, signal, errno, pid) in listOf(
            listOf(0, 0, 0, 0), listOf(13, 0, 0, 0), listOf(-1, 0, 0, 0),
            listOf(5, 9, 0, 0), listOf(5, -1, 0, 0), listOf(5, 15, -1, 0),
            listOf(5, 15, 4096, 0), listOf(5, 15, 4, -1)
        )) {
            rejects { ChrootWireProtocol.stopReason(ByteBuffer.allocate(16).putInt(reason).putInt(signal).putInt(errno).putInt(pid).array()) }
        }
    }

    private val pwriteFrame = byteArrayOf(
        65,74,67,82, 0,1, 0,-121, 0,0,0,31,
        1,2,3,4,5,6,7,8, 1, 0x10,0x20,0x30,0x40,0x50,0x60,0x70,-128, 0,0,0x12,0x34,
        47,65,32,98,47,120,45,95,46,57
    )
    private val truncateFrame = byteArrayOf(
        65,74,67,82, 0,1, 0,-121, 0,0,0,23,
        0,0,0,0,0,0,0,1, 2, 127,-1,-1,-1,-1,-1,-1,-1, 0,0,0,0, 47,122
    )
    private val utf8Frame = byteArrayOf(
        65,74,67,82, 0,1, 0,-121, 0,0,0,40,
        1,2,3,4,5,6,7,8, 1, 0x10,0x20,0x30,0x40,0x50,0x60,0x70,-128, 0,0,0x12,0x34,
        47,-28,-72,-83,-26,-106,-121,47,-16,-97,-104,-128,-16,-96,-128,-128,101,-52,-127
    )
    private val decisionFrame = byteArrayOf(65,74,67,82, 0,1, 0,9, 0,0,0,9, 1,2,3,4,5,6,7,8, 1)
    private val reviewId = 0x0102030405060708L

    private fun reviewBody(id: Long = 1, op: Int = 1, offset: Long = 0, size: Int = 1,
                           path: ByteArray = byteArrayOf(47, 120)): ByteArray =
        ByteBuffer.allocate(21 + path.size).putLong(id).put(op.toByte()).putLong(offset).putInt(size).put(path).array()

    private fun rejectsBody(type: ChrootFrameType, body: ByteArray) {
        val output = ByteArrayOutputStream()
        rejects { ChrootWireProtocol.write(output, type, body) }
        assertEquals(0, output.size())
        val wire = ByteBuffer.allocate(12 + body.size).putInt(0x414a4352).putShort(1)
            .putShort(type.wire.toShort()).putInt(body.size).put(body).array()
        rejects { ChrootWireProtocol.read(wire.inputStream()) }
        when (type) {
            ChrootFrameType.WRITE_REVIEW -> rejects { ChrootWireProtocol.writeReview(body) }
            ChrootFrameType.WRITE_DECISION -> rejects { ChrootWireProtocol.writeDecision(body, reviewId) }
            else -> throw AssertionError("Expected review or decision")
        }
    }

    @Test
    fun writeReviewsMatchNativeGoldenFrames() {
        val vectors = listOf(
            pwriteFrame to ChrootWriteReview(reviewId, ChrootWriteOp.PWRITE, 0x1020304050607080L, 0x1234, "/A b/x-_.9"),
            utf8Frame to ChrootWriteReview(reviewId, ChrootWriteOp.PWRITE, 0x1020304050607080L, 0x1234, "/中文/😀𠀀e\u0301"),
            truncateFrame to ChrootWriteReview(1, ChrootWriteOp.TRUNCATE, Long.MAX_VALUE, 0, "/z")
        )
        for ((wire, expected) in vectors) {
            val input = wire.inputStream()
            val frame = checkNotNull(ChrootWireProtocol.read(input))
            assertEquals(ChrootFrameType.WRITE_REVIEW, frame.type)
            assertEquals(expected, ChrootWireProtocol.writeReview(frame.body))
            assertArrayEquals(wire, encoded(frame.type, frame.body))
            assertNull(ChrootWireProtocol.read(input))
        }
    }

    @Test
    fun writeDecisionsMatchNativeWireAndOnlyThePendingId() {
        for (allow in listOf(false, true)) {
            val choice: Byte = if (allow) 1 else 0
            val wire = decisionFrame.copyOf().also { it[it.lastIndex] = choice }
            val body = ChrootWireProtocol.writeDecision(id = reviewId, allowOnce = allow)
            assertArrayEquals(wire, encoded(ChrootFrameType.WRITE_DECISION, body))
            val frame = checkNotNull(ChrootWireProtocol.read(wire.inputStream()))
            assertEquals(ChrootFrameType.WRITE_DECISION, frame.type)
            assertEquals(ChrootWriteDecision(reviewId, allow), ChrootWireProtocol.writeDecision(frame.body, expectedId = reviewId))
            for (wrong in listOf(0L, -1L, reviewId + 1)) rejects { ChrootWireProtocol.writeDecision(frame.body, wrong) }
        }
        for (id in listOf(1L, Long.MAX_VALUE)) {
            val body = ChrootWireProtocol.writeDecision(id, true)
            assertEquals(ChrootWriteDecision(id, true), ChrootWireProtocol.writeDecision(body, id))
        }
        for (id in listOf(0L, -1L, Long.MIN_VALUE)) {
            try {
                ChrootWireProtocol.writeDecision(id, true)
                throw AssertionError("Expected invalid decision id")
            } catch (_: IllegalArgumentException) { }
            rejectsBody(ChrootFrameType.WRITE_DECISION, ByteBuffer.allocate(9).putLong(id).put(1).array())
        }
        for (flag in listOf(2, 127, 128, 255)) {
            rejectsBody(ChrootFrameType.WRITE_DECISION, ByteBuffer.allocate(9).putLong(reviewId).put(flag.toByte()).array())
        }
    }

    @Test
    fun writeReviewsEnforceUnsignedFieldsAndBoundTheEndOffsetWithoutOverflow() {
        for (body in listOf(
            reviewBody(), reviewBody(id = Long.MAX_VALUE, offset = Long.MAX_VALUE - 1),
            reviewBody(offset = Long.MAX_VALUE - 65536, size = 65536), reviewBody(op = 2, size = 0),
            reviewBody(op = 2, offset = Long.MAX_VALUE, size = 0)
        )) {
            val wire = encoded(ChrootFrameType.WRITE_REVIEW, body)
            assertArrayEquals(body, checkNotNull(ChrootWireProtocol.read(wire.inputStream())).body)
        }
        for (body in listOf(
            reviewBody(id = 0), reviewBody(id = Long.MIN_VALUE), reviewBody(id = -1),
            reviewBody(op = 0), reviewBody(op = 3), reviewBody(op = 255),
            reviewBody(offset = -1), reviewBody(op = 2, offset = Long.MIN_VALUE, size = 0),
            reviewBody(size = 0), reviewBody(size = 65537), reviewBody(size = -1),
            reviewBody(offset = Long.MAX_VALUE), reviewBody(offset = Long.MAX_VALUE - 65535, size = 65536),
            reviewBody(op = 2, size = 1)
        )) rejectsBody(ChrootFrameType.WRITE_REVIEW, body)
    }

    @Test
    fun displayPathsAcceptPrintableAsciiLabelsAndEnforceByteStructure() {
        for (byte in 0..255) {
            val body = reviewBody(path = byteArrayOf(47, 97, byte.toByte(), 98))
            if (byte in 0x20..0x7e && byte != '\\'.code) {
                assertEquals("/a${byte.toChar()}b", ChrootWireProtocol.writeReview(body).path)
                val frame = checkNotNull(ChrootWireProtocol.read(encoded(ChrootFrameType.WRITE_REVIEW, body).inputStream()))
                assertArrayEquals(body, frame.body)
            } else rejectsBody(ChrootFrameType.WRITE_REVIEW, body)
        }
        val maxPath = ("/" + "a".repeat(255)).repeat(15) + "/" + "x".repeat(254)
        assertEquals(4095, maxPath.length)
        for (path in listOf("/z", "/.hidden/...", "/" + "x".repeat(255), maxPath)) {
            val body = reviewBody(path = path.toByteArray())
            val frame = checkNotNull(ChrootWireProtocol.read(encoded(ChrootFrameType.WRITE_REVIEW, body).inputStream()))
            assertEquals(path, ChrootWireProtocol.writeReview(frame.body).path)
        }
        for (path in listOf("", "/", "aa", "//a", "/a/", "/a//b", "/.", "/..", "/a/./b", "/a/../b", "/a/.", "/a/..",
                            "/" + "x".repeat(256), maxPath + "x")) {
            rejectsBody(ChrootFrameType.WRITE_REVIEW, reviewBody(path = path.toByteArray()))
        }
    }

    @Test
    fun utf8DisplayPathsRoundTripWithTheirOriginalBytes() {
        for (path in listOf(
            "/中文/文件.txt", "/emoji 😀/𠀀", "/e\u0301/é", "/'\"`;\$() &|<>*?[]{}!#~=",
            "/\u00a0/\u07ff/\u0800/\ud7ff/\ue000/\ufffd/\uffff", "/\ud800\udc00/\udbff\udfff",
            "/\u2029/\u202f/\u2065/\u206a"
        )) {
            val pathBytes = path.toByteArray(Charsets.UTF_8)
            val body = reviewBody(path = pathBytes)
            val wire = encoded(ChrootFrameType.WRITE_REVIEW, body)
            val frame = checkNotNull(ChrootWireProtocol.read(wire.inputStream()))
            assertEquals(path, ChrootWireProtocol.writeReview(frame.body).path)
            assertArrayEquals(pathBytes, frame.body.copyOfRange(21, frame.body.size))
            assertArrayEquals(wire, encoded(frame.type, frame.body))
        }
    }

    @Test
    fun utf8DisplayPathLimitsCountBytesAcrossMultibyteAndSupplementaryCharacters() {
        val maxPath = ("/" + "中".repeat(85)).repeat(15) + "/" + "中".repeat(84) + "xx"
        assertEquals(4095, maxPath.toByteArray(Charsets.UTF_8).size)
        for (path in listOf("/" + "中".repeat(85), "/" + "😀".repeat(63) + "xxx", maxPath)) {
            val body = reviewBody(path = path.toByteArray(Charsets.UTF_8))
            val frame = checkNotNull(ChrootWireProtocol.read(encoded(ChrootFrameType.WRITE_REVIEW, body).inputStream()))
            assertEquals(path, ChrootWireProtocol.writeReview(frame.body).path)
        }
        for (path in listOf("/" + "中".repeat(85) + "x", "/" + "😀".repeat(64),
                            "/" + "😀".repeat(63) + "xxxx", maxPath + "x",
                            "/中文//文件", "/中文/", "/中文/.", "/中文/..", "/中文/./文件", "/中文/../文件")) {
            rejectsBody(ChrootFrameType.WRITE_REVIEW, reviewBody(path = path.toByteArray(Charsets.UTF_8)))
        }
    }

    @Test
    fun malformedUtf8SurrogatesOverlongAndOutOfRangePathsAreRejected() {
        val sequences = listOf(
            listOf(0x80), listOf(0xbf), listOf(0xc0,0x80), listOf(0xc0,0xaf), listOf(0xc1,0xbf),
            listOf(0xc2), listOf(0xc2,0x20), listOf(0xdf,0xff),
            listOf(0xe0,0x80,0x80), listOf(0xe0,0x9f,0xbf), listOf(0xe0,0xa0),
            listOf(0xe1,0x80), listOf(0xe1,0x80,0x20), listOf(0xed,0xa0,0x80), listOf(0xed,0xaf,0xbf),
            listOf(0xed,0xb0,0x80), listOf(0xed,0xbf,0xbf), listOf(0xef,0xbf),
            listOf(0xf0,0x80,0x80,0xaf), listOf(0xf0,0x8f,0xbf,0xbf), listOf(0xf0,0x90,0x80),
            listOf(0xf1,0x80,0x20,0x80), listOf(0xf4,0x90,0x80,0x80), listOf(0xf4,0xbf,0xbf,0xbf),
            listOf(0xf5,0x80,0x80,0x80), listOf(0xf8,0x88,0x80,0x80,0x80),
            listOf(0xfc,0x84,0x80,0x80,0x80,0x80), listOf(0xfe), listOf(0xff),
            listOf(0xc2,0xa0,0x80), listOf(0xed,0xa0,0xbd,0xed,0xb8,0x80)
        )
        for (sequence in sequences) {
            val bytes = sequence.map { it.toByte() }.toByteArray()
            rejectsBody(ChrootFrameType.WRITE_REVIEW, reviewBody(path = byteArrayOf(47) + bytes))
            rejectsBody(ChrootFrameType.WRITE_REVIEW, reviewBody(path = byteArrayOf(47, 97) + bytes + byteArrayOf(98)))
        }
    }

    @Test
    fun utf8ControlAndDirectionalFormattingCharactersAreRejected() {
        val forbidden = (0..0x1f) + (0x7f..0x9f) + listOf('\\'.code) + (0x202a..0x202e) + (0x2066..0x2069)
        for (codepoint in forbidden) {
            val path = "/中${codepoint.toChar()}文"
            rejectsBody(ChrootFrameType.WRITE_REVIEW, reviewBody(path = path.toByteArray(Charsets.UTF_8)))
        }
    }

    @Test
    fun reviewPathAndWrittenBytesStayFrozenWhenSourceArraysAreReused() {
        val path = "/中文/😀𠀀e\u0301"
        val source = reviewBody(path = path.toByteArray(Charsets.UTF_8))
        val expected = source.copyOf()
        val frame = ChrootFrame(ChrootFrameType.WRITE_REVIEW, source)
        val review = ChrootWireProtocol.writeReview(frame.body)
        source.fill(0)
        assertArrayEquals(expected, frame.body)
        frame.body.fill(0)
        assertEquals(path, review.path)
        val outgoing = expected.copyOf()
        val output = object : ByteArrayOutputStream() {
            override fun write(value: Int) {
                outgoing.fill(0)
                super.write(value)
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                outgoing.fill(0)
                super.write(bytes, offset, length)
            }
        }
        ChrootWireProtocol.write(output, ChrootFrameType.WRITE_REVIEW, outgoing)
        assertArrayEquals(ByteArray(outgoing.size), outgoing)
        assertArrayEquals(encoded(ChrootFrameType.WRITE_REVIEW, expected), output.toByteArray())
    }

    @Test
    fun reviewFrameLengthBoundsAreCheckedBeforeReadingAnyBody() {
        for ((gold, lengths) in listOf(
            pwriteFrame to listOf(0, 21, 22, 4117, Int.MAX_VALUE, -1),
            decisionFrame to listOf(0, 8, 10, Int.MAX_VALUE, -1)
        )) {
            for (length in lengths) {
                val header = gold.copyOf(12).also { ByteBuffer.wrap(it).putInt(8, length) }
                val input = (header + 42.toByte()).inputStream()
                rejects { ChrootWireProtocol.read(input) }
                assertEquals(1, input.available())
            }
            rejects { ChrootWireProtocol.read(gold.copyOf(gold.size - 1).inputStream()) }
        }
        for (n in listOf(8, 10)) rejectsBody(ChrootFrameType.WRITE_DECISION, ByteArray(n))
        for (n in listOf(22, 4117)) rejectsBody(ChrootFrameType.WRITE_REVIEW, ByteArray(n))
    }

    @Test
    fun wellFormedReviewsAndDecisionsAreNotControlCommands() {
        for (wire in listOf(pwriteFrame, utf8Frame, decisionFrame)) {
            val frame = checkNotNull(ChrootWireProtocol.read(wire.inputStream()))
            try {
                ChrootControlChannel.encodeControl(frame.type, frame.body)
                throw AssertionError("Unexpected control command")
            } catch (_: IllegalArgumentException) { }
        }
    }

    @Test
    fun frameCopiesItsInputAndControlsStayWithinNativeRanges() {
        val source = byteArrayOf(1, 2, 3)
        val frame = ChrootFrame(ChrootFrameType.STDOUT, source)
        source.fill(0)
        assertArrayEquals(byteArrayOf(1, 2, 3), frame.body)
        assertTrue(encoded(ChrootFrameType.HEARTBEAT).size == 12)
        assertArrayEquals(byteArrayOf(0, 1, 16, 0), ChrootWireProtocol.resize(1, 4096))
        try {
            ChrootWireProtocol.resize(0, 1)
            throw AssertionError("Expected invalid terminal dimensions")
        } catch (_: IllegalArgumentException) {
        }
    }
}
