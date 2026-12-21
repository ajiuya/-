package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.filepreview.data.PreviewPaths
import com.aicode.feature.filepreview.data.PreviewSource
import com.aicode.feature.filepreview.domain.CachedHtml
import com.aicode.feature.filepreview.domain.PreviewKind
import com.aicode.feature.filepreview.domain.PreviewLimits
import com.aicode.feature.filepreview.domain.PreviewTypes
import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal object ToolHtmlPreviewCache {
    const val DIRECTORY = "tool-html-previews"
    private const val MAX_BYTES = 64L * 1024 * 1024
    private const val MAX_FILES = 256
    private val idPattern = Regex("[a-f0-9]{64}")
    private val writes = Mutex()

    fun eligible(attachment: AgentAttachment): Boolean = !attachment.isImage &&
        attachment.sizeBytes in 1L..PreviewLimits.TEXT_BYTES.toLong() &&
        '?' !in attachment.containerPath && '#' !in attachment.containerPath &&
        PreviewTypes.kind(attachment.containerPath) == PreviewKind.HTML

    suspend fun stage(cacheDir: File, sessionId: String?, messageId: String, attachments: List<AgentAttachment>): Batch? {
        if (sessionId.isNullOrBlank() || messageId.isBlank()) return null
        val root = writes.withLock { optional { directory(cacheDir, create = true) } } ?: return null
        val staged = mutableMapOf<String, File>()
        try {
            val cards = attachments.mapIndexed { index, item ->
                currentCoroutineContext().ensureActive()
                if (!eligible(item)) return@mapIndexed item
                optional {
                    val bytes = readExact(File(item.localPath), item.sizeBytes)
                    val id = identity(sessionId, messageId, index, item, bytes)
                    val temp = Files.createTempFile(root.toPath(), ".html-", ".tmp")
                    staged[id] = temp.toFile()
                    Files.write(temp, bytes, NOFOLLOW_LINKS, WRITE)
                    item.copy(inlineHtmlId = id)
                } ?: item
            }
            currentCoroutineContext().ensureActive()
            if (cards != attachments && MessagePersistenceUseCase.encodeAttachmentsIfFits(cards) != null) {
                return Batch(root, cards, staged)
            }
        } catch (failure: Throwable) {
            staged.values.forEach { it.delete() }
            throw failure
        }
        staged.values.forEach { it.delete() }
        return null
    }

    class Batch internal constructor(
        private val root: File,
        private val cards: List<AgentAttachment>,
        private val staged: Map<String, File>
    ) : AutoCloseable {
        suspend fun publish(): List<AgentAttachment> = writes.withLock {
            val created = mutableListOf<File>()
            try {
                val stored = cards.map { item ->
                    currentCoroutineContext().ensureActive()
                    val id = item.inlineHtmlId ?: return@map item
                    optional {
                        val target = File(root, "$id.copy")
                        val existed = Files.exists(target.toPath(), NOFOLLOW_LINKS)
                        Files.move(staged.getValue(id).toPath(), target.toPath(), ATOMIC_MOVE)
                        if (!existed) created.add(target)
                        item
                    } ?: item.copy(inlineHtmlId = null)
                }
                currentCoroutineContext().ensureActive()
                optional { trim(root, stored.mapNotNullTo(hashSetOf()) { it.inlineHtmlId }) }
                stored
            } catch (failure: Throwable) {
                created.forEach { it.delete() }
                throw failure
            }
        }

        override fun close() { staged.values.forEach { it.delete() } }
    }

    fun open(cacheDir: File, sessionId: String, messageId: String, index: Int, attachment: AgentAttachment): PreviewSource? {
        val id = attachment.inlineHtmlId ?: return null
        if (!eligible(attachment) || !idPattern.matches(id) || sessionId.isBlank() || messageId.isBlank()) return null
        return optional {
            val root = directory(cacheDir, create = false)
            val snapshot = File(root, "$id.copy")
            val bytes = readExact(snapshot, attachment.sizeBytes)
            if (identity(sessionId, messageId, index, attachment, bytes) != id) return null
            val paths = PreviewPaths.entry(attachment.containerPath, literal = true)
            PreviewSource(paths, attachment.sizeBytes, Job(), null, null, snapshot, root, CachedHtml(bytes)) {}
        }
    }

    private fun directory(cacheDir: File, create: Boolean): File {
        val root = File(cacheDir.canonicalFile, DIRECTORY)
        if (create && !Files.exists(root.toPath(), NOFOLLOW_LINKS)) Files.createDirectory(root.toPath())
        require(root == root.canonicalFile && Files.isDirectory(root.toPath(), NOFOLLOW_LINKS))
        return root
    }

    private fun readExact(file: File, size: Long): ByteArray {
        require(file.isAbsolute && Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS))
        return FileChannel.open(file.toPath(), READ, NOFOLLOW_LINKS).use { channel ->
            require(channel.size() == size)
            val buffer = ByteBuffer.allocate(size.toInt())
            while (buffer.hasRemaining()) require(channel.read(buffer) > 0)
            require(channel.size() == size)
            buffer.array()
        }
    }

    private fun identity(sessionId: String, messageId: String, index: Int, item: AgentAttachment, bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (field in listOf(sessionId, messageId, index.toString(), item.containerPath)) {
            digest.update("${field.length}:$field".toByteArray())
        }
        return digest.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun trim(root: File, keep: Set<String>) {
        val files = root.listFiles().orEmpty().filter {
            it.extension == "copy" && idPattern.matches(it.nameWithoutExtension) && Files.isRegularFile(it.toPath(), NOFOLLOW_LINKS)
        }
        var bytes = files.sumOf { it.length() }
        var count = files.size
        for (file in files.sortedBy { it.lastModified() }) {
            if (bytes <= MAX_BYTES && count <= MAX_FILES) break
            if (file.nameWithoutExtension in keep) continue
            val size = file.length()
            if (Files.deleteIfExists(file.toPath())) {
                bytes -= size
                count--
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
}
