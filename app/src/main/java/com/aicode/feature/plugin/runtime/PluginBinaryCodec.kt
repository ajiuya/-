package com.aicode.feature.plugin.runtime

import com.aicode.feature.plugin.domain.PluginJson
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.JsonObject

internal enum class BinaryFrameType(val code: Byte) {
    REQ(1), RESP(2), ERR(3), STREAM_DATA(4), STREAM_END(5), EVENT(6), PING(7), PONG(8), WINDOW_UPDATE(9);

    companion object {
        fun fromCode(code: Byte): BinaryFrameType = entries.firstOrNull { it.code == code }
            ?: throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC frame type is invalid")
    }
}

internal data class BinaryFrame(
    val type: BinaryFrameType,
    val streamId: UInt,
    val meta: ByteArray = EMPTY_BYTES,
    val payload: ByteArray = EMPTY_BYTES
) {
    override fun equals(other: Any?): Boolean = other is BinaryFrame && type == other.type &&
        streamId == other.streamId && meta.contentEquals(other.meta) && payload.contentEquals(other.payload)

    override fun hashCode(): Int = 31 * (31 * (31 * type.hashCode() + streamId.hashCode()) + meta.contentHashCode()) + payload.contentHashCode()

    companion object { val EMPTY_BYTES = ByteArray(0) }
}

internal object PluginBinaryCodec {
    const val MAGIC: Short = 0x4143
    const val VERSION: Byte = 1
    const val HEADER_BYTES = 16
    const val MAX_META_BYTES = 1024 * 1024
    const val MAX_PAYLOAD_BYTES = 16 * 1024 * 1024
    const val DEFAULT_CHUNK_BYTES = 64 * 1024
    const val STREAM_WINDOW_BYTES = 256 * 1024
    const val MIN_STREAM_FRAME_COST = 4 * 1024

    fun streamFrameCost(metaBytes: Int, payloadBytes: Int): Int =
        maxOf(MIN_STREAM_FRAME_COST, HEADER_BYTES + metaBytes + payloadBytes)

    fun readFrame(
        input: InputStream,
        onStart: () -> Unit = {},
        checkCurrent: () -> Unit = {},
        onBytes: (Int) -> Unit = {},
        beforeBody: (Int) -> Unit = {}
    ): BinaryFrame? {
        val header = ByteArray(HEADER_BYTES)
        checkCurrent()
        val first = input.read(header, 0, 1)
        if (first < 0) return null
        if (first == 0) stalled()
        onStart()
        onBytes(first)
        checkCurrent()
        readFully(input, header, 1, checkCurrent, onBytes)
        val buffer = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        if (buffer.short != MAGIC || buffer.get() != VERSION) invalid("IPC header is invalid")
        val type = BinaryFrameType.fromCode(buffer.get())
        val streamId = buffer.int.toUInt()
        val metaLength = buffer.int.toUInt().toLong()
        val payloadLength = buffer.int.toUInt().toLong()
        if (metaLength > MAX_META_BYTES || payloadLength > MAX_PAYLOAD_BYTES) {
            throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "IPC frame exceeds the byte limit")
        }
        beforeBody((metaLength + payloadLength).toInt())
        val meta = ByteArray(metaLength.toInt())
        val payload = ByteArray(payloadLength.toInt())
        readFully(input, meta, 0, checkCurrent, onBytes)
        readFully(input, payload, 0, checkCurrent, onBytes)
        decodeMeta(meta)
        return BinaryFrame(type, streamId, meta, payload)
    }

    fun writeFrame(output: OutputStream, frame: BinaryFrame) {
        if (frame.meta.size > MAX_META_BYTES || frame.payload.size > MAX_PAYLOAD_BYTES) {
            throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "IPC frame exceeds the byte limit")
        }
        decodeMeta(frame.meta)
        val header = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN)
            .putShort(MAGIC).put(VERSION).put(frame.type.code).putInt(frame.streamId.toInt())
            .putInt(frame.meta.size).putInt(frame.payload.size).array()
        output.write(header)
        output.write(frame.meta)
        output.write(frame.payload)
        output.flush()
    }

    fun encodeMeta(meta: JsonObject): ByteArray = meta.toString().toByteArray(Charsets.UTF_8).also {
        if (it.size > MAX_META_BYTES) throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "IPC metadata exceeds the byte limit")
    }

    fun decodeMeta(bytes: ByteArray): JsonObject {
        if (bytes.isEmpty()) return JsonObject(emptyMap())
        if (bytes.size > MAX_META_BYTES) throw PluginProcessException("PLUGIN_OUTPUT_LIMIT", "IPC metadata exceeds the byte limit")
        return try {
            PluginJson.parse(decodeUtf8(bytes)) as? JsonObject ?: invalid("IPC metadata must be an object")
        } catch (error: PluginProcessException) { throw error }
        catch (_: Exception) { invalid("IPC metadata is invalid") }
    }

    fun decodeUtf8(bytes: ByteArray): String = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: Exception) { invalid("IPC text is not valid UTF-8") }

    private fun readFully(input: InputStream, bytes: ByteArray, start: Int, checkCurrent: () -> Unit, onBytes: (Int) -> Unit) {
        var offset = start
        while (offset < bytes.size) {
            checkCurrent()
            val count = input.read(bytes, offset, bytes.size - offset)
            checkCurrent()
            if (count < 0) throw PluginProcessException("PLUGIN_IPC_TRUNCATED", "IPC stream ended inside a frame")
            if (count == 0) stalled()
            onBytes(count)
            offset += count
        }
    }

    private fun stalled(): Nothing = throw PluginProcessException("PLUGIN_STREAM_STALLED", "IPC stream made no progress")
    private fun invalid(message: String): Nothing = throw PluginProcessException("PLUGIN_IPC_INVALID", message)
}
