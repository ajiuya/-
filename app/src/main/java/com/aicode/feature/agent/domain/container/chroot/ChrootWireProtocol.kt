package com.aicode.feature.agent.domain.container.chroot

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

internal enum class ChrootFrameType(val wire: Int) {
    LAUNCH(1), GO(2), STDIN(3), STDIN_EOF(4), RESIZE(5), SIGNAL(6), HEARTBEAT(7), STOP(8), WRITE_DECISION(9), WATCH(10),
    READY(128), STDOUT(129), STDERR(130), EXIT(131), CLEANUP(132), ERROR(133), STOP_REASON(134), WRITE_REVIEW(135), STATS(136)
}

internal enum class ChrootWriteOp(val wire: Int) { PWRITE(1), TRUNCATE(2) }

/** The UTF-8 path is an untrusted display label; never use it as shell input, file identity or permission. */
internal data class ChrootWriteReview(val id: Long, val op: ChrootWriteOp, val offset: Long, val size: Int, val path: String)

internal data class ChrootWriteDecision(val id: Long, val allowOnce: Boolean)

internal class ChrootFrame(val type: ChrootFrameType, body: ByteArray) {
    val body: ByteArray = body.copyOf()
}

internal object ChrootWireProtocol {
    private const val MAGIC = 0x414a4352
    private const val VERSION = 1
    private const val MAX_DATA = 64 * 1024
    private const val WRITE_REVIEW_FIXED_BYTES = 21
    private const val WRITE_PATH_MIN_BYTES = 2
    private const val WRITE_PATH_MAX_BYTES = 4095
    private const val WRITE_COMPONENT_MAX_BYTES = 255
    private const val WRITE_MAX_SIZE = 65536
    private const val WRITE_DECISION_BYTES = 9
    private const val WRITE_DENY: Byte = 0
    private const val WRITE_ALLOW_ONCE: Byte = 1

    fun read(input: InputStream): ChrootFrame? {
        val first = input.read()
        if (first < 0) return null
        val bytes = ByteArray(12)
        bytes[0] = first.toByte()
        try {
            DataInputStream(input).readFully(bytes, 1, 11)
        } catch (_: EOFException) {
            throw ProtocolException("Incomplete runtime frame header")
        }
        val header = ByteBuffer.wrap(bytes)
        if (header.int != MAGIC || header.short.toInt() != VERSION) {
            throw ProtocolException("Unsupported runtime frame")
        }
        val wire = header.short.toInt() and 0xffff
        val type = ChrootFrameType.entries.firstOrNull { it.wire == wire }
            ?: throw ProtocolException("Unsupported runtime frame type")
        val length = header.int
        validateLength(type, length)
        val body = ByteArray(length)
        try {
            DataInputStream(input).readFully(body)
        } catch (_: EOFException) {
            throw ProtocolException("Incomplete runtime frame body")
        }
        validateReviewBody(type, body)
        return ChrootFrame(type, body)
    }

    fun write(output: OutputStream, type: ChrootFrameType, body: ByteArray = byteArrayOf()) {
        validateLength(type, body.size)
        // Write the same review bytes that were validated, even if the caller reuses its buffer.
        val payload = when (type) {
            ChrootFrameType.WRITE_REVIEW, ChrootFrameType.WRITE_DECISION -> body.copyOf().also { validateReviewBody(type, it) }
            else -> body
        }
        synchronized(output) {
            val stream = DataOutputStream(output)
            stream.writeInt(MAGIC)
            stream.writeShort(VERSION)
            stream.writeShort(type.wire)
            stream.writeInt(payload.size)
            stream.write(payload)
            stream.flush()
        }
    }

    fun resize(columns: Int, rows: Int): ByteArray {
        require(columns in 1..4096 && rows in 1..4096)
        return ByteBuffer.allocate(4).putShort(columns.toShort()).putShort(rows.toShort()).array()
    }

    fun exit(body: ByteArray): ChrootProcessExit {
        if (body.size != 8) throw ProtocolException("Invalid runtime exit frame")
        val buffer = ByteBuffer.wrap(body)
        val kind = buffer.int
        val code = buffer.int
        if (kind !in 0..1 || code < 0 || (kind == 0 && code > 255) || (kind == 1 && code !in 1..64)) {
            throw ProtocolException("Invalid runtime exit status")
        }
        return ChrootProcessExit(if (kind == 0) code else null, if (kind == 1) code else null)
    }

    fun cleanup(body: ByteArray): ChrootCleanupResult {
        if (body.size != 1 || body[0].toInt() !in 0..1) throw ProtocolException("Invalid runtime cleanup frame")
        return if (body[0].toInt() == 0) ChrootCleanupResult.VERIFIED else ChrootCleanupResult.UNKNOWN
    }

    fun stopReason(body: ByteArray): ChrootNativeStopEvidence {
        if (body.size != 16) throw ProtocolException("Invalid runtime stop reason frame")
        val buffer = ByteBuffer.wrap(body)
        val reason = ChrootNativeStopReason.entries.firstOrNull { it.id == buffer.getInt(0) }
            ?: throw ProtocolException("Invalid runtime stop reason")
        val signal = buffer.getInt(4)
        val errno = buffer.getInt(8)
        val senderPid = buffer.getInt(12)
        if (signal !in setOf(0, 1, 2, 15) || errno !in 0..4095 || senderPid < 0) {
            throw ProtocolException("Invalid runtime stop reason fields")
        }
        return ChrootNativeStopEvidence(reason, signal.takeUnless { it == 0 }, errno.takeUnless { it == 0 },
            senderPid.takeUnless { it == 0 })
    }

    fun writeReview(body: ByteArray): ChrootWriteReview {
        validateLength(ChrootFrameType.WRITE_REVIEW, body.size)
        val buffer = ByteBuffer.wrap(body)
        val id = buffer.long
        val wire = buffer.get().toInt()
        val op = ChrootWriteOp.entries.firstOrNull { it.wire == wire } ?: throw ProtocolException("Invalid write review operation")
        val offset = buffer.long
        val size = buffer.int
        val validSize = when (op) {
            ChrootWriteOp.PWRITE -> size in 1..WRITE_MAX_SIZE && offset <= Long.MAX_VALUE - size
            ChrootWriteOp.TRUNCATE -> size == 0
        }
        if (id <= 0 || offset < 0 || !validSize) throw ProtocolException("Invalid write review fields")
        return ChrootWriteReview(id, op, offset, size, displayPath(body))
    }

    private fun displayPath(body: ByteArray): String {
        val path = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(body, WRITE_REVIEW_FIXED_BYTES, body.size - WRITE_REVIEW_FIXED_BYTES)).toString()
        } catch (_: CharacterCodingException) {
            throw ProtocolException("Invalid UTF-8 write review path")
        }
        if (!path.startsWith('/')) throw ProtocolException("Invalid write review path")
        for (c in path) {
            if (c <= '\u001f' || c in '\u007f'..'\u009f' || c == '\\' ||
                c in '\u202a'..'\u202e' || c in '\u2066'..'\u2069') throw ProtocolException("Invalid write review path")
        }
        var start = WRITE_REVIEW_FIXED_BYTES + 1
        for (i in start..body.size) {
            if (i == body.size || body[i] == '/'.code.toByte()) {
                val n = i - start
                if (n !in 1..WRITE_COMPONENT_MAX_BYTES || (n == 1 && body[start] == '.'.code.toByte()) ||
                    (n == 2 && body[start] == '.'.code.toByte() && body[start + 1] == '.'.code.toByte())) {
                    throw ProtocolException("Invalid write review path")
                }
                start = i + 1
            }
        }
        return path
    }

    fun writeDecision(id: Long, allowOnce: Boolean): ByteArray {
        require(id > 0) { "Invalid write decision id" }
        return ByteBuffer.allocate(WRITE_DECISION_BYTES).putLong(id).put(if (allowOnce) WRITE_ALLOW_ONCE else WRITE_DENY).array()
    }

    private fun parseWriteDecision(body: ByteArray): ChrootWriteDecision {
        validateLength(ChrootFrameType.WRITE_DECISION, body.size)
        val buffer = ByteBuffer.wrap(body)
        val id = buffer.long
        val choice = buffer.get()
        if (id <= 0 || (choice != WRITE_DENY && choice != WRITE_ALLOW_ONCE)) throw ProtocolException("Invalid write decision")
        return ChrootWriteDecision(id, choice == WRITE_ALLOW_ONCE)
    }

    fun writeDecision(body: ByteArray, expectedId: Long): ChrootWriteDecision {
        val decision = parseWriteDecision(body)
        if (decision.id != expectedId) throw ProtocolException("Write decision does not match pending review")
        return decision
    }

    private fun validateReviewBody(type: ChrootFrameType, body: ByteArray) {
        when (type) {
            ChrootFrameType.WRITE_REVIEW -> writeReview(body)
            ChrootFrameType.WRITE_DECISION -> parseWriteDecision(body)
            else -> Unit
        }
    }

    private fun validateLength(type: ChrootFrameType, length: Int) {
        val valid = length in 0..ChrootLaunch.MAX_PAYLOAD_BYTES && when (type) {
            ChrootFrameType.LAUNCH -> length > 0
            ChrootFrameType.GO, ChrootFrameType.STDIN_EOF, ChrootFrameType.HEARTBEAT, ChrootFrameType.STOP -> length == 0
            ChrootFrameType.STDIN, ChrootFrameType.STDOUT, ChrootFrameType.STDERR -> length <= MAX_DATA
            ChrootFrameType.RESIZE -> length == 4
            ChrootFrameType.WATCH, ChrootFrameType.SIGNAL, ChrootFrameType.CLEANUP -> length == 1
            ChrootFrameType.STATS, ChrootFrameType.READY -> length == 32
            ChrootFrameType.EXIT -> length == 8
            ChrootFrameType.ERROR -> length in 1..1024
            ChrootFrameType.STOP_REASON -> length == 16
            ChrootFrameType.WRITE_REVIEW -> length in
                (WRITE_REVIEW_FIXED_BYTES + WRITE_PATH_MIN_BYTES)..(WRITE_REVIEW_FIXED_BYTES + WRITE_PATH_MAX_BYTES)
            ChrootFrameType.WRITE_DECISION -> length == WRITE_DECISION_BYTES
        }
        if (!valid) throw ProtocolException("Invalid runtime frame length")
    }
}

data class ChrootProcessExit(val code: Int?, val signal: Int?) {
    val terminalStatus: Int get() = code ?: -checkNotNull(signal)
}

enum class ChrootCleanupResult { VERIFIED, UNKNOWN }
