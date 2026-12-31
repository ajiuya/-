package com.aicode.feature.workspace.domain.chroot

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class ChrootFileOperationException(
    val errno: Int,
    val guestPath: String? = null,
    val operation: String? = null,
    val targetGuestPath: String? = null,
    cause: Throwable? = null
) : IOException(buildString {
    append("Chroot file operation rejected: $errno")
    operation?.let { append("; operation=$it") }
    guestPath?.let { append("; path=${it.replace("\n", "\\n").replace("\r", "\\r")}") }
    targetGuestPath?.let { append("; target=${it.replace("\n", "\\n").replace("\r", "\\r")}") }
}, cause) {
    fun withGuestPath(path: String): ChrootFileOperationException = if (guestPath != null) this else
        ChrootFileOperationException(errno, path, operation ?: "request", targetGuestPath, this)
}

internal data class ChrootFileStat(
    val kind: Int,
    val mode: Int,
    val size: Long,
    val modifiedMs: Long,
    val device: Long,
    val inode: Long
)

internal class ChrootFileTransportException(val timedOut: Boolean, cause: IOException? = null) :
    IOException(if (timedOut) "Chroot file request timed out" else "Chroot file transport closed", cause)

internal class ChrootFileWorkerClient(
    input: InputStream,
    private val output: OutputStream,
    private val checkCurrent: () -> Unit,
    private val closeTransport: () -> Unit,
    private val requestTimeoutMs: Long = 30_000L,
) : AutoCloseable {
    private enum class CloseReason { CLOSED, TIMEOUT }
    private val closed = AtomicReference<CloseReason?>()
    private val lane = Any()
    private val response = DataInputStream(input)
    private val header = ByteBuffer.allocate(HEADER_BYTES)
    private var nextRequestId = 1

    fun stat(path: String, followFinal: Boolean = true): ChrootFileStat = request(1, path, {
        string(path)
        writeInt(if (followFinal) 1 else 0)
    }) { stat() }

    fun list(path: String): List<Pair<String, ChrootFileStat>> = request(2, path, { string(path) }) {
        val count = readInt()
        if (count !in 0..10000) throw ProtocolException("Invalid chroot directory count")
        List(count) {
            val name = string()
            if (name.isEmpty() || name == "." || name == ".." || '/' in name || '\u0000' in name) {
                throw ProtocolException("Invalid chroot directory name")
            }
            name to stat()
        }
    }

    fun resolve(path: String, followFinal: Boolean): String = request(3, path, {
        string(path)
        writeInt(if (followFinal) 1 else 0)
    }) { string().also { if (!it.startsWith('/')) throw ProtocolException("Invalid resolved chroot path") } }

    fun openRead(path: String): InputStream {
        val handle = request(4, path, { string(path) }) { handle() }
        return object : InputStream() {
            private var released = false
            private var exhausted = false
            private val single = ByteArray(1)

            override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
                if (length == 0) return 0
                if (exhausted) return -1
                if (released) throw IOException("Chroot read stream closed")
                try {
                    val bytes = request(5, path, { writeInt(handle); writeInt(minOf(length, MAX_CHUNK)) }) {
                        val count = readInt()
                        if (count !in 0..minOf(length, MAX_CHUNK)) throw ProtocolException("Invalid chroot read length")
                        ByteArray(count).also(::readFully)
                    }
                    if (bytes.isEmpty()) {
                        exhausted = true
                        close()
                        return -1
                    }
                    bytes.copyInto(buffer, offset)
                    return bytes.size
                } catch (failure: Throwable) {
                    runCatching { close() }
                    throw failure
                }
            }

            override fun close() {
                if (!released) {
                    released = true
                    request(6, path, { writeInt(handle) }) { Unit }
                }
            }
        }
    }

    fun write(path: String, source: InputStream, overwrite: Boolean): Long {
        val handle = request(7, path, { string(path); writeInt(if (overwrite) 1 else 0) }) { handle() }
        var committed = false
        try {
            val buffer = ByteArray(MAX_CHUNK)
            var total = 0L
            while (true) {
                checkCurrent()
                val count = source.read(buffer)
                if (count < 0) break
                if (count == 0) throw IOException("File upload made no progress")
                total += count
                if (total > MAX_WRITE_BYTES) throw IOException("Chroot file upload exceeds the stream limit")
                request(8, path, { writeInt(handle); writeInt(count); write(buffer, 0, count) }) { Unit }
            }
            val result = request(9, path, { writeInt(handle) }) { readLong() }
            if (result != total) throw ProtocolException("Chroot file commit size mismatch")
            committed = true
            return result
        } finally {
            if (!committed) runCatching { request(10, path, { writeInt(handle) }) { Unit } }
        }
    }

    fun write(path: String, overwrite: Boolean, writer: (OutputStream) -> Unit): Long {
        val handle = request(7, path, { string(path); writeInt(if (overwrite) 1 else 0) }) { handle() }
        var committed = false
        var accepting = true
        var total = 0L
        val sink = object : OutputStream() {
            override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)
            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
                if (!accepting) throw IOException("Chroot staging write stream closed")
                var at = offset
                while (at < offset + length) {
                    checkCurrent()
                    val count = minOf(MAX_CHUNK, offset + length - at)
                    if (total > MAX_WRITE_BYTES - count) throw IOException("Chroot file upload exceeds the stream limit")
                    request(8, path, { writeInt(handle); writeInt(count); write(buffer, at, count) }) { Unit }
                    total += count
                    at += count
                }
            }
            override fun close() { accepting = false }
        }
        try {
            writer(sink)
            accepting = false
            checkCurrent()
            val result = request(9, path, { writeInt(handle) }) { readLong() }
            if (result != total) throw ProtocolException("Chroot file commit size mismatch")
            committed = true
            return result
        } finally {
            accepting = false
            if (!committed) runCatching { request(10, path, { writeInt(handle) }) { Unit } }
        }
    }

    fun mkdirs(path: String) = request(11, path, { string(path) }) { Unit }

    fun delete(path: String, recursive: Boolean) = request(12, path, {
        string(path)
        writeInt(if (recursive) 1 else 0)
    }) { Unit }

    fun rename(source: String, target: String, overwrite: Boolean) = request(13, source, {
        string(source)
        string(target)
        writeInt(if (overwrite) 1 else 0)
    }, targetPath = target) { Unit }

    private fun <T> request(
        opcode: Int,
        path: String,
        encode: DataOutputStream.() -> Unit,
        targetPath: String? = null,
        decode: DataInputStream.() -> T
    ): T = synchronized(lane) {
        closed.get()?.let { throw ChrootFileTransportException(it == CloseReason.TIMEOUT) }
        checkCurrent()
        val requestId = nextRequestId
        val buffer = ByteArrayOutputStream()
        DataOutputStream(buffer).apply {
            writeInt(MAGIC)
            writeShort(1)
            writeShort(opcode)
            writeInt(requestId)
            writeInt(0)
            encode()
        }
        val size = buffer.size() - HEADER_BYTES
        if (size > MAX_FRAME) throw IOException("Chroot file request is oversized")
        val frame = buffer.toByteArray()
        ByteBuffer.wrap(frame).putInt(HEADER_BYTES - Int.SIZE_BYTES, size)
        nextRequestId = if (requestId == Int.MAX_VALUE) 1 else requestId + 1
        val completion = Any()
        var pending = true
        fun finishResponse(): Unit = synchronized(completion) {
            pending = false
            closed.get()?.let { throw ChrootFileTransportException(it == CloseReason.TIMEOUT) }
        }
        val timeout = deadlines.schedule({
            val expired = synchronized(completion) { pending && closed.compareAndSet(null, CloseReason.TIMEOUT) }
            if (expired) closeTransport()
        }, requestTimeoutMs, TimeUnit.MILLISECONDS)
        try {
            val payload = exchange(frame, opcode, requestId)
            checkCurrent()
            val result = DataInputStream(ByteArrayInputStream(payload))
            val errno = result.readInt()
            if (errno !in 0..4095) throw ProtocolException("Invalid chroot file errno")
            if (errno != 0) {
                if (result.available() != 0) throw ProtocolException("Unexpected chroot file error body")
                finishResponse()
                throw ChrootFileOperationException(errno, path, OPERATIONS[opcode], targetPath)
            }
            val value = result.decode()
            if (result.available() != 0) throw ProtocolException("Trailing chroot file response bytes")
            checkCurrent()
            finishResponse()
            value
        } catch (failure: ChrootFileOperationException) {
            throw failure
        } catch (failure: Throwable) {
            runCatching { close() }.exceptionOrNull()?.let { if (it !== failure) failure.addSuppressed(it) }
            throw failure
        } finally {
            synchronized(completion) { pending = false }
            timeout.cancel(false)
        }
    }

    private fun exchange(frame: ByteArray, opcode: Int, requestId: Int): ByteArray = try {
        // Each write becomes a runtime STDIN frame. Keep the protocol header and body together.
        output.write(frame)
        output.flush()
        response.readFully(header.array())
        val size = header.getInt(12)
        if (header.getInt(0) != MAGIC || header.getShort(4).toInt() != 1 ||
            (header.getShort(6).toInt() and 0xffff) != (opcode or 0x8000) ||
            header.getInt(8) != requestId || size !in 4..MAX_FRAME) {
            throw ProtocolException("Invalid chroot file response header")
        }
        ByteArray(size).also(response::readFully)
    } catch (failure: ProtocolException) {
        throw failure
    } catch (failure: IOException) {
        throw ChrootFileTransportException(closed.get() == CloseReason.TIMEOUT, failure)
    }

    override fun close() {
        if (closed.compareAndSet(null, CloseReason.CLOSED)) closeTransport()
    }

    private fun DataOutputStream.string(value: String) {
        require('\u0000' !in value)
        val encoded = Charsets.UTF_8.newEncoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(value))
        require(encoded.remaining() in 1..4096)
        val bytes = ByteArray(encoded.remaining()).also(encoded::get)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.string(): String {
        val length = readInt()
        if (length !in 1..4096) throw ProtocolException("Invalid chroot file text length")
        val bytes = ByteArray(length).also(::readFully)
        val value = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(bytes)).toString()
        if ('\u0000' in value) throw ProtocolException("Invalid chroot file text")
        return value
    }

    private fun DataInputStream.stat(): ChrootFileStat {
        val stat = ChrootFileStat(readInt(), readInt(), readLong(), readLong(), readLong(), readLong())
        if (stat.kind !in 1..3 || stat.mode !in 0..0xffff || stat.size < 0 || stat.device <= 0 || stat.inode <= 0) {
            throw ProtocolException("Invalid chroot file metadata")
        }
        return stat
    }

    private fun DataInputStream.handle(): Int = readInt().also {
        if (it <= 0) throw ProtocolException("Invalid chroot file handle")
    }

    companion object {
        private val OPERATIONS = listOf("", "stat", "list", "resolve", "open-read", "read", "close",
            "begin-write", "write", "commit-write", "abort", "mkdirs", "delete", "rename")
        private const val MAGIC = 0x414a4657
        private const val HEADER_BYTES = 16
        private const val MAX_FRAME = 1024 * 1024
        private const val MAX_CHUNK = 64 * 1024
        private const val MAX_WRITE_BYTES = 512L * 1024 * 1024
        private val deadlines = ScheduledThreadPoolExecutor(1) { task ->
            Thread(task, "chroot-file-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }
    }
}
