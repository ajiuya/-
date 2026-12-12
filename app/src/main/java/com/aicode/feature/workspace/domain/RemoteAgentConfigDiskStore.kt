package com.aicode.feature.workspace.domain

import com.aicode.core.security.KeystoreCipher
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 磁盘只提供已通过本次远端清单校验的正文，不能提供目录清单或连接身份。 */
internal class RemoteAgentConfigDiskStore(
    private val directory: () -> File,
    private val encrypt: (ByteArray) -> ByteArray = KeystoreCipher::encryptBytes,
    private val decrypt: (ByteArray) -> ByteArray = KeystoreCipher::decryptBytes,
    private val maxEntries: Int = 24,
    private val maxBytes: Long = 64L * 1024 * 1024
) {
    class Hit(val bodies: Map<String, String>, val complete: Boolean)

    private val disk = Mutex()

    suspend fun load(key: RemoteAgentConfigKey, manifest: Map<String, RemoteAgentConfigFingerprint>): Hit? =
        disk.withLock {
            val context = currentCoroutineContext()
            context.ensureActive()
            optional {
                val root = directory().toPath()
                if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return@optional null
                val file = root.resolve("${key.diskIdentity}.snapshot")
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS)) return@optional null
                val length = Files.size(file)
                require(length in 1L..minOf(MAX_RECORD_BYTES.toLong(), maxBytes))
                val encrypted = ByteArray(length.toInt())
                DataInputStream(Files.newInputStream(file, NOFOLLOW_LINKS)).use {
                    it.readFully(encrypted)
                    require(it.read() == -1)
                }
                context.ensureActive()
                val input = DataInputStream(decrypt(encrypted).inputStream())
                require(input.readInt() == FORMAT && input.readField(64).contentEquals(key.diskIdentity.toByteArray()))
                val count = input.readInt()
                require(count in 0..RemoteAgentConfigProtocol.MAX_FILES)
                val seen = hashSetOf<String>()
                val bodies = linkedMapOf<String, String>()
                repeat(count) {
                    context.ensureActive()
                    val path = RemoteAgentConfigProtocol.strictText(input.readField(RemoteAgentConfigProtocol.MAX_PATH_BYTES))
                    require(seen.add(path))
                    val body = input.readField(RemoteAgentConfigProtocol.MAX_FILE_BYTES)
                    val expected = manifest[path] ?: return@repeat
                    if (expected.size == body.size && RemoteAgentConfigProtocol.sha256(body) == expected.sha256) {
                        require(0.toByte() !in body)
                        bodies[path] = RemoteAgentConfigProtocol.strictText(body)
                    }
                }
                require(input.available() == 0)
                Hit(bodies, count == manifest.size && bodies.size == count)
            }
        }

    suspend fun save(
        key: RemoteAgentConfigKey,
        manifest: Map<String, RemoteAgentConfigFingerprint>,
        contents: Map<String, String>,
        publish: (() -> Unit) -> Unit
    ) = disk.withLock {
        val context = currentCoroutineContext()
        context.ensureActive()
        val temp = optional {
            val id = key.diskIdentity.toByteArray()
            val size = 12L + id.size + manifest.entries.sumOf { (path, fp) -> 8L + path.toByteArray().size + fp.size }
            if (size > MAX_RECORD_BYTES || size > maxBytes) return@optional null
            val buffer = ByteBuffer.allocate(size.toInt()).putInt(FORMAT).putInt(id.size).put(id).putInt(contents.size)
            for ((path, text) in contents) {
                context.ensureActive()
                val name = path.toByteArray()
                val body = text.toByteArray()
                buffer.putInt(name.size).put(name).putInt(body.size).put(body)
            }
            val bytes = encrypt(buffer.array())
            if (bytes.isEmpty() || bytes.size > MAX_RECORD_BYTES || bytes.size > maxBytes) return@optional null
            context.ensureActive()
            val root = directory().toPath()
            if (!Files.exists(root, NOFOLLOW_LINKS)) Files.createDirectory(root)
            if (!Files.isDirectory(root, NOFOLLOW_LINKS)) return@optional null
            val temp = Files.createTempFile(root, "snapshot-", ".tmp")
            try {
                FileChannel.open(temp, WRITE, NOFOLLOW_LINKS).use { file ->
                    val data = ByteBuffer.wrap(bytes)
                    while (data.hasRemaining()) {
                        context.ensureActive()
                        if (file.write(data) <= 0) throw IOException("Incomplete configuration snapshot")
                    }
                    file.force(true)
                }
                temp
            } catch (failure: Throwable) {
                optional { Files.deleteIfExists(temp) }
                throw failure
            }
        } ?: return@withLock
        try {
            context.ensureActive()
            val target = temp.resolveSibling("${key.diskIdentity}.snapshot")
            var moved = false
            publish {
                moved = optional { Files.move(temp, target, ATOMIC_MOVE, REPLACE_EXISTING) } != null
            }
            if (moved) optional { trim(target.toFile()) }
        } finally {
            optional { Files.deleteIfExists(temp) }
        }
        Unit
    }

    private fun DataInputStream.readField(limit: Int): ByteArray {
        val length = readInt()
        require(length in 0..minOf(limit, available()))
        return ByteArray(length).also { readFully(it) }
    }

    private fun trim(current: File) {
        val files = current.parentFile!!.listFiles().orEmpty().filter {
            if (!Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)) return@filter false
            if (TEMP_NAME.matches(it.name)) optional { Files.deleteIfExists(it.toPath()) }
            SNAPSHOT_NAME.matches(it.name)
        }.sortedByDescending { it.lastModified() }
        var count = 1
        var bytes = current.length()
        for (file in files) {
            if (file == current) continue
            val size = file.length()
            if (count >= maxEntries || size > maxBytes - bytes) {
                Files.deleteIfExists(file.toPath())
            } else {
                count++
                bytes += size
            }
        }
    }

    private inline fun <T> optional(block: () -> T): T? = try {
        block()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val FORMAT = 1
        const val MAX_RECORD_BYTES = 10 * 1024 * 1024
        val SNAPSHOT_NAME = Regex("[0-9a-f]{64}\\.snapshot")
        val TEMP_NAME = Regex("snapshot-[0-9]+\\.tmp")
    }
}
