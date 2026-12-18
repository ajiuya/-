package com.aicode.feature.agent.domain.container.chroot

import com.aicode.feature.agent.domain.container.runtime.ChrootInspection
import com.aicode.feature.backup.domain.BackupCrypto
import java.io.DataInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.DELETE_ON_CLOSE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

internal data class ChrootArchiveCounts(val entries: Int, val bytes: Long)

internal class ChrootRestoration(
    val input: InputStream,
    val counts: ChrootArchiveCounts,
    val checkCurrent: () -> Unit
)

internal object ChrootSnapshot {
    const val MAX_ENTRIES = 1_048_576
    const val MAX_CONTENT = 32L * 1024 * 1024 * 1024
    private const val MAX_STREAM = MAX_CONTENT + 256L * 1024 * 1024
    // The archive signature identifies the on-disk format, not the app that owns the destination.
    private val header = "MOLI-CHROOT/1/arm64-v8a\n".toByteArray(Charsets.US_ASCII)

    fun homeHeader(uid: Int, packageName: String, home: ChrootFileIdentity): ByteArray {
        require(uid % 100_000 in 10_000..99_999)
        val variant = when (packageName) {
            "com.ajiu" -> 0
            "com.ajiu.debug" -> 1
            "com.ajiu.beta" -> 2
            else -> throw IOException("Unsupported CHROOT package")
        }
        return ByteBuffer.allocate(32).putInt(0x4d484f31).putInt(uid).putInt(variant).putInt(0)
            .putLong(home.device).putLong(home.inode).array()
    }

    fun inspection(stream: InputStream): ChrootInspection {
        val data = DataInputStream(stream)
        val magic = data.readInt()
        val flags = data.readInt()
        val root = data.readLong()
        val home = data.readLong()
        val views = data.readInt()
        if (magic != 0x4d495331 || flags !in 0..31 || root < 0 || home < 0 || views !in 0..4096 ||
            (views > 0) != (flags and 2 != 0) || data.readInt() != 0 || data.read() != -1
        ) throw IOException("Invalid CHROOT inspection result")
        val measured = flags and 8 != 0
        val busy = when {
            flags and 1 != 0 -> true
            flags and 16 != 0 -> false
            else -> null
        }
        return ChrootInspection(busy, root.takeIf { measured }, home.takeIf { measured }, views, flags and 4 != 0)
    }

    private class Envelope(private val progress: (Long) -> Unit) {
        private val prefix = ByteArray(4)
        private val tail = ByteArray(16)
        private var received = 0L

        fun accept(bytes: ByteArray, offset: Int, length: Int) {
            if (received > MAX_STREAM - length) throw IOException("CHROOT snapshot exceeds its limit")
            if (received < 4) bytes.copyInto(prefix, received.toInt(), offset, offset + minOf(length, 4 - received.toInt()))
            val n = minOf(length, tail.size)
            if (n < tail.size) tail.copyInto(tail, 0, n, tail.size)
            bytes.copyInto(tail, tail.size - n, offset + length - n, offset + length)
            received += length
            progress(received)
        }

        fun finish(): ChrootArchiveCounts {
            val data = ByteBuffer.wrap(tail)
            val entries = data.int
            val content = data.long
            if (received < 21 || ByteBuffer.wrap(prefix).int != 0x4d534231 || entries !in 1..MAX_ENTRIES ||
                content !in 0..MAX_CONTENT || content > received - 20 || data.int != 0x454e4431
            ) throw IOException("Invalid CHROOT snapshot envelope")
            return ChrootArchiveCounts(entries, content)
        }
    }

    fun encrypt(
        source: InputStream, target: OutputStream, password: CharArray,
        progress: (Long) -> Unit, verifiedExit: () -> Unit
    ) {
        require(password.isNotEmpty())
        val envelope = Envelope(progress)
        val stream = object : FilterInputStream(source) {
            private val single = ByteArray(1)
            override fun read(): Int = if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 255
            override fun read(bytes: ByteArray, offset: Int, length: Int): Int =
                `in`.read(bytes, offset, length).also { count ->
                    if (count > 0) envelope.accept(bytes, offset, count)
                    else if (count == 0 && length > 0) throw IOException("Stalled CHROOT snapshot")
                }
        }
        val digest = MessageDigest.getInstance("SHA-256")
        target.write(header)
        BackupCrypto.encryptStream(stream, DigestOutputStream(target, digest), password)
        envelope.finish()
        // A valid GCM ending alone cannot prove that the native archive writer exited normally.
        verifiedExit()
        target.write(digest.digest())
        target.flush()
    }

    suspend fun <T> decrypt(
        source: InputStream, directory: File, password: CharArray, progress: (Long) -> Unit,
        checkCurrent: () -> Unit, consume: suspend (ChrootRestoration) -> T
    ): T {
        require(password.isNotEmpty())
        checkCurrent()
        val input = DataInputStream(source)
        if (!ByteArray(header.size).also(input::readFully).contentEquals(header)) throw IOException("Invalid CHROOT backup format")
        val path = directory.toPath().resolve(".chroot-${UUID.randomUUID()}")
        // Authenticate the complete archive before opening an installation intent. The unlinked
        // descriptor keeps plaintext out of normal cache listings even if the process is killed.
        FileChannel.open(path, setOf(CREATE_NEW, READ, WRITE, NOFOLLOW_LINKS, DELETE_ON_CLOSE),
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))).use { channel ->
            if (Files.exists(path, NOFOLLOW_LINKS)) throw IOException("Private CHROOT staging requires unlink-on-open")
            val envelope = Envelope(progress)
            val staged = Channels.newOutputStream(channel)
            val digest = MessageDigest.getInstance("SHA-256")
            val sink = object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()))
                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    checkCurrent()
                    envelope.accept(bytes, offset, length)
                    staged.write(bytes, offset, length)
                }
            }
            BackupCrypto.decryptStream(DigestInputStream(input, digest), sink, password, allowLegacy = false)
            val expected = ByteArray(32).also(input::readFully)
            if (!MessageDigest.isEqual(digest.digest(), expected) || input.read() != -1) throw IOException("Invalid CHROOT backup checksum")
            val counts = envelope.finish()
            checkCurrent()
            channel.position(0)
            return consume(ChrootRestoration(Channels.newInputStream(channel), counts, checkCurrent))
        }
    }
}
