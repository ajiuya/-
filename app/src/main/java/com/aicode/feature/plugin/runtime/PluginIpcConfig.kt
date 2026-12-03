package com.aicode.feature.plugin.runtime

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import com.aicode.feature.plugin.data.PluginFiles
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal interface BinarySocketConnection : Closeable {
    val inputStream: InputStream
    val outputStream: OutputStream
}

internal fun interface BinaryConnector {
    suspend fun connect(): BinarySocketConnection
}

internal class LocalSocketBinaryConnector(
    private val socketFile: File,
    private val checkSocket: () -> Unit,
    private val connectTimeoutMs: Int = 5_000
) : BinaryConnector {
    override suspend fun connect(): BinarySocketConnection {
        var acquired: LocalSocket? = null
        try {
            return withContext(Dispatchers.IO) {
                checkSocket()
                val socket = LocalSocket()
                acquired = socket
                val deadlineOwner = SupervisorJob()
                try {
                    CoroutineScope(deadlineOwner + Dispatchers.IO).launch {
                        delay(connectTimeoutMs.toLong())
                        runCatching { socket.close() }
                    }
                    socket.connect(LocalSocketAddress(socketFile.absolutePath, LocalSocketAddress.Namespace.FILESYSTEM))
                    checkSocket()
                } finally { deadlineOwner.cancel() }
                object : BinarySocketConnection {
                    override val inputStream: InputStream = object : InputStream() {
                        override fun read(): Int {
                            val bytes = ByteArray(1)
                            return if (read(bytes, 0, 1) < 0) -1 else bytes[0].toInt() and 255
                        }
                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            val count = socket.inputStream.read(bytes, offset, length)
                            val descriptors = socket.ancillaryFileDescriptors
                            if (!descriptors.isNullOrEmpty()) {
                                descriptors.forEach { runCatching { Os.close(it) } }
                                throw PluginProcessException("PLUGIN_IPC_INVALID", "IPC descriptor transfer is not supported")
                            }
                            return count
                        }
                    }
                    override val outputStream: OutputStream = socket.outputStream
                    override fun close() {
                        runCatching { socket.shutdownInput() }
                        runCatching { socket.shutdownOutput() }
                        socket.close()
                    }
                }
            }.also { acquired = null }
        } finally { acquired?.let { runCatching { it.close() } } }
    }
}

internal data class PluginIpcFileIdentity(val device: Long, val inode: Long, val uid: Int, val gid: Int, val mode: Int)

internal class PluginIpcConfig(
    val containerSocketPath: String,
    val token: String,
    val connector: BinaryConnector,
    val checkCurrent: () -> Unit = {},
    val cleanup: () -> Boolean = { true },
    val announcementTimeoutMs: Long = 2_000L
) {
    init {
        require(token.isNotEmpty() && token.length <= 256)
        require(containerSocketPath.toByteArray(Charsets.UTF_8).size in 1..107)
        require(announcementTimeoutMs in 1..5_000L)
    }

    companion object {
        fun create(
            pluginsRoot: File,
            readIdentity: (File) -> PluginIpcFileIdentity = { file -> Os.lstat(file.absolutePath).let {
                PluginIpcFileIdentity(it.st_dev, it.st_ino, it.st_uid, it.st_gid, it.st_mode)
            } },
            containerPath: (File) -> String
        ): PluginIpcConfig {
            val root = pluginsRoot.absoluteFile.toPath().normalize().toFile()
            PluginFiles.ensureDirectory(root)
            val rootIdentity = PluginDependencyTarget.directoryIdentity(root)
            val rootOwner = readIdentity(root)
            val ipcRoot = File(root, ".ipc")
            if (!Files.exists(ipcRoot.toPath(), NOFOLLOW_LINKS)) {
                try { Files.createDirectory(ipcRoot.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))) }
                catch (error: java.nio.file.FileAlreadyExistsException) { }
            }
            fun privateDirectory(file: File): String {
                val identity = PluginDependencyTarget.directoryIdentity(file)
                val owner = readIdentity(file)
                if (owner.uid != rootOwner.uid || owner.gid != rootOwner.gid ||
                    Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS) != PosixFilePermissions.fromString("rwx------")) {
                    throw PluginProcessException("PLUGIN_IPC_PATH_INVALID", "IPC directory permissions are invalid")
                }
                return identity
            }
            val parentIdentity = privateDirectory(ipcRoot)
            val generation = File(ipcRoot, UUID.randomUUID().toString().replace("-", "").take(12))
            Files.createDirectory(generation.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            val generationIdentity = privateDirectory(generation)
            val socket = File(generation, "s")
            val socketLock = Any()
            var socketIdentity: Pair<Long, Long>? = null
            fun checkDirectories() {
                if (PluginDependencyTarget.directoryIdentity(root) != rootIdentity || privateDirectory(ipcRoot) != parentIdentity ||
                    privateDirectory(generation) != generationIdentity) {
                    throw PluginProcessException("PLUGIN_IPC_PATH_INVALID", "IPC directory identity changed")
                }
            }
            fun checkSocket() {
                checkDirectories()
                val stat = readIdentity(socket)
                if ((stat.mode and 61440) != 49152 || (stat.mode and 511) != 384 || stat.uid != rootOwner.uid || stat.gid != rootOwner.gid) {
                    throw PluginProcessException("PLUGIN_IPC_PATH_INVALID", "IPC socket identity or permissions are invalid")
                }
                synchronized(socketLock) {
                    val identity = stat.device to stat.inode
                    if (socketIdentity != null && socketIdentity != identity) {
                        throw PluginProcessException("PLUGIN_IPC_PATH_INVALID", "IPC socket was replaced")
                    }
                    socketIdentity = identity
                }
                checkDirectories()
            }
            try {
                checkDirectories()
                val guest = containerPath(socket)
                if (!guest.startsWith("/root/.aicode/plugins/.ipc/") ||
                    socket.absolutePath.toByteArray(Charsets.UTF_8).size > 107 || guest.toByteArray(Charsets.UTF_8).size > 107) {
                    throw PluginProcessException("PLUGIN_IPC_PATH_INVALID", "IPC socket path exceeds the supported boundary")
                }
                val secret = ByteArray(32).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it.toInt() and 255) }
                return PluginIpcConfig(guest, secret, LocalSocketBinaryConnector(socket, ::checkSocket), ::checkDirectories, cleanup = {
                    try {
                        checkDirectories()
                        if (Files.exists(socket.toPath(), NOFOLLOW_LINKS)) {
                            val stat = readIdentity(socket)
                            if ((stat.mode and 61440) != 49152 || stat.uid != rootOwner.uid || stat.gid != rootOwner.gid || synchronized(socketLock) {
                                    socketIdentity != null && socketIdentity != (stat.device to stat.inode)
                                }) throw PluginProcessException("PLUGIN_IPC_PATH_INVALID", "IPC socket was replaced")
                            Files.delete(socket.toPath())
                        }
                        checkDirectories()
                        Files.delete(generation.toPath())
                        true
                    } catch (_: Exception) { false }
                })
            } catch (error: Throwable) {
                runCatching { checkDirectories(); Files.delete(generation.toPath()) }
                throw error
            }
        }
    }
}
