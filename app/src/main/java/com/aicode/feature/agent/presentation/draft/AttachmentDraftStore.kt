package com.aicode.feature.agent.presentation.draft

import android.content.Context
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.presentation.AgentAttachment
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.encoding.decodeStructure
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream

@Serializable
internal data class AttachmentDraftKey(
    val sessionId: String,
    val workspacePath: String,
    val sourceIdentity: String
)

@Serializable
internal data class AttachmentDraftItem(
    val attachment: AgentAttachment,
    val image: AgentImage? = null,
    val id: String
)

internal data class AttachmentDraftAcceptance(
    val key: AttachmentDraftKey,
    val itemIds: Set<String>
)

@Singleton
class AttachmentDraftStore internal constructor(directory: File) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(draftDirectory(context))

    private val root = directory.toPath().toAbsolutePath().normalize()
    private val mutex = Mutex()
    private val json = Json { encodeDefaults = true }
    private val acceptedIds = HashMap<String, MutableMap<String, MutableSet<String>>>()
    private val deletedSessions = HashSet<String>()
    private val acceptedEvents = MutableSharedFlow<AttachmentDraftAcceptance>(extraBufferCapacity = 32)
    internal val accepted: SharedFlow<AttachmentDraftAcceptance> = acceptedEvents.asSharedFlow()

    internal suspend fun read(key: AttachmentDraftKey): List<AttachmentDraftItem> = mutex.withLock {
        withContext(Dispatchers.IO) {
            validateKey(key)
            val session = sessionDirectory(key.sessionId, create = false) ?: return@withContext emptyList()
            val operation = currentCoroutineContext()
            readRecord(session.resolve("${keyHash(key)}.json"), key, operation::ensureActive)
        }
    }

    internal suspend fun write(key: AttachmentDraftKey, items: List<AttachmentDraftItem>): Unit = mutex.withLock {
        withContext(Dispatchers.IO) {
            val operation = currentCoroutineContext()
            writeLocked(key, items.take(MAX_ITEMS + 1), operation::ensureActive)
        }
    }

    internal suspend fun removeAccepted(key: AttachmentDraftKey, itemIds: Set<String>): Set<String> {
        validateKey(key)
        val ids = snapshotItemIds(itemIds)
        val operation = currentCoroutineContext()
        return withContext(NonCancellable) {
            val remainingIds = mutex.withLock {
                withContext(Dispatchers.IO) io@{
                    operation.ensureActive()
                    val sessionHash = sha256(key.sessionId)
                    if (sessionHash in deletedSessions) return@io emptySet<String>()
                    val hash = keyHash(key)
                    val session = sessionDirectory(key.sessionId, create = false)
                    val current = if (session == null) emptyList() else {
                        readRecord(session.resolve("$hash.json"), key, operation::ensureActive)
                    }
                    val accepted = acceptedIds[sessionHash]?.get(hash).orEmpty()
                    val remaining = current.filterNot { it.id in ids || it.id in accepted }
                    if (remaining.size != current.size) {
                        writeLocked(key, remaining, operation::ensureActive, validateExisting = false)
                    }
                    if (ids.isNotEmpty()) {
                        acceptedIds.getOrPut(sessionHash) { HashMap() }
                            .getOrPut(hash) { HashSet() }.addAll(ids)
                    }
                    Collections.unmodifiableSet(remaining.mapTo(LinkedHashSet()) { it.id })
                }
            }
            if (ids.isNotEmpty()) acceptedEvents.emit(AttachmentDraftAcceptance(key, ids))
            remainingIds
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun writeLocked(
        key: AttachmentDraftKey,
        snapshot: List<AttachmentDraftItem>,
        checkActive: () -> Unit,
        validateExisting: Boolean = true
    ) {
        validateKey(key)
        validateItems(snapshot)
        val sessionHash = sha256(key.sessionId)
        if (sessionHash in deletedSessions) {
            if (snapshot.isEmpty()) return
            throw CancellationException("Attachment draft session was removed")
        }
        val hash = keyHash(key)
        val accepted = acceptedIds[sessionHash]?.get(hash).orEmpty()
        val remaining = snapshot.filterNot { it.id in accepted }
        val session = sessionDirectory(key.sessionId, create = remaining.isNotEmpty()) ?: return
        checkActive()
        val target = session.resolve("$hash.json")
        if (snapshot.isNotEmpty() && validateExisting) readRecord(target, key, checkActive)
        if (remaining.isEmpty()) {
            ownedFiles(session, hash).forEach { deleteRegularFile(it) }
            return
        }

        checkActive()
        val temporary = session.resolve("$hash.${UUID.randomUUID()}.tmp")
        var ownsTemporary = false
        var failure: Throwable? = null
        try {
            requireDirectoryChain(session)
            FileChannel.open(temporary, CREATE_NEW, WRITE, NOFOLLOW_LINKS).use { channel ->
                ownsTemporary = true
                val output = BoundedDraftOutputStream(
                    Channels.newOutputStream(channel), MAX_RECORD_BYTES, checkActive
                )
                json.encodeToStream(DraftRecord(VERSION, key, remaining), output)
                output.flush()
                channel.force(true)
            }
            checkActive()
            requireDirectoryChain(session)
            regularAttributes(temporary) ?: throw IOException("Attachment draft temporary file disappeared")
            regularAttributes(target)
            Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
            ownsTemporary = false
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            if (ownsTemporary) {
                try {
                    deleteRegularFile(temporary)
                } catch (cleanup: Throwable) {
                    if (failure == null) throw cleanup
                    failure.addSuppressed(cleanup)
                }
            }
        }
    }

    internal suspend fun removeSession(sessionId: String, permanently: Boolean = true): Unit = mutex.withLock {
        withContext(Dispatchers.IO) {
            validateText(sessionId, MAX_SESSION_CHARS, "sessionId", allowEmpty = false)
            val session = sessionDirectory(sessionId, create = false)
            if (session != null) {
                val owned = ownedFiles(session)
                owned.forEach { deleteRegularFile(it) }
                requireDirectoryChain(session)
                val empty = Files.newDirectoryStream(session).use { !it.iterator().hasNext() }
                if (empty) Files.delete(session)
            }
            val sessionHash = sha256(sessionId)
            if (permanently) deletedSessions.add(sessionHash)
            acceptedIds.remove(sessionHash)
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun readRecord(
        target: Path,
        expectedKey: AttachmentDraftKey,
        checkActive: () -> Unit
    ): List<AttachmentDraftItem> {
        requireDirectoryChain(target.parent)
        val attributes = regularAttributes(target) ?: return emptyList()
        if (attributes.size() > MAX_RECORD_BYTES) throw IOException("Attachment draft record exceeds its byte limit")
        val record = BoundedDraftInputStream(
            Files.newInputStream(target, READ, NOFOLLOW_LINKS), MAX_RECORD_BYTES, checkActive
        ).use { json.decodeFromStream<DraftRecord>(it) }
        if (record.version != VERSION) throw IOException("Unsupported attachment draft version")
        validateKey(record.key)
        if (record.key != expectedKey) throw IOException("Attachment draft key does not match its record")
        if (record.items.isEmpty()) throw IOException("Attachment draft record has no items")
        validateItems(record.items)
        return record.items
    }

    private fun sessionDirectory(sessionId: String, create: Boolean): Path? {
        if (!directory(root, create)) return null
        return root.resolve(sha256(sessionId)).takeIf { directory(it, create) }
    }

    private fun directory(path: Path, create: Boolean): Boolean {
        if (!directoryChainExists(path.parent)) {
            if (create) throw IOException("Attachment draft parent directory is missing")
            return false
        }
        val attributes = attributes(path)
        if (attributes == null) {
            if (!create) return false
            Files.createDirectory(path)
        } else if (!attributes.isDirectory || attributes.isSymbolicLink) {
            throw IOException("Attachment draft directory is not a real directory")
        }
        requireDirectoryChain(path)
        return true
    }

    private fun directoryChainExists(path: Path): Boolean {
        var current = path.root
        for (part in path) {
            current = current.resolve(part)
            val attributes = attributes(current) ?: return false
            if (!attributes.isDirectory || attributes.isSymbolicLink) {
                throw IOException("Attachment draft directory contains an unsafe path component")
            }
        }
        return true
    }

    private fun requireDirectoryChain(path: Path) {
        if (!directoryChainExists(path)) throw IOException("Attachment draft directory disappeared")
    }

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    }

    private fun regularAttributes(path: Path): BasicFileAttributes? {
        val attributes = attributes(path) ?: return null
        if (!attributes.isRegularFile || attributes.isSymbolicLink) {
            throw IOException("Attachment draft entry is not a regular file")
        }
        return attributes
    }

    private fun ownedFiles(session: Path, hash: String? = null): List<Path> {
        requireDirectoryChain(session)
        return Files.newDirectoryStream(session).use { entries ->
            entries.filter { entry ->
                val name = entry.fileName.toString()
                val owned = RECORD_NAME.matches(name) || TEMPORARY_NAME.matches(name)
                owned && (hash == null || name.startsWith("$hash."))
            }.onEach { entry ->
                regularAttributes(entry) ?: throw IOException("Attachment draft entry disappeared")
            }.toList()
        }
    }

    private fun deleteRegularFile(path: Path) {
        requireDirectoryChain(path.parent)
        regularAttributes(path) ?: return
        Files.delete(path)
    }

    private fun keyHash(key: AttachmentDraftKey): String = sha256(json.encodeToString(key))

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
}

@Serializable
private data class DraftRecord(
    val version: Int,
    val key: AttachmentDraftKey,
    @Serializable(with = DraftItemsSerializer::class)
    val items: List<AttachmentDraftItem>
)

private object DraftItemsSerializer : KSerializer<List<AttachmentDraftItem>> {
    private val delegate = ListSerializer(AttachmentDraftItem.serializer())
    override val descriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<AttachmentDraftItem>) {
        delegate.serialize(encoder, value)
    }

    @OptIn(ExperimentalSerializationApi::class)
    override fun deserialize(decoder: Decoder): List<AttachmentDraftItem> = decoder.decodeStructure(descriptor) {
        val items = ArrayList<AttachmentDraftItem>(MAX_ITEMS)
        if (decodeSequentially()) {
            val size = decodeCollectionSize(descriptor)
            if (size !in 0..MAX_ITEMS) throw SerializationException("Too many attachment draft items")
            repeat(size) { index ->
                items.add(decodeSerializableElement(descriptor, index, AttachmentDraftItem.serializer()))
            }
        } else {
            while (true) {
                val index = decodeElementIndex(descriptor)
                if (index == CompositeDecoder.DECODE_DONE) break
                if (index != items.size || items.size >= MAX_ITEMS) {
                    throw SerializationException("Too many attachment draft items")
                }
                items.add(decodeSerializableElement(descriptor, index, AttachmentDraftItem.serializer()))
            }
        }
        items
    }
}

private class BoundedDraftInputStream(
    private val input: InputStream,
    private val limit: Int,
    private val checkActive: () -> Unit
) : InputStream() {
    private var consumed = 0

    override fun read(): Int {
        checkActive()
        val value = input.read()
        if (value >= 0) account(1)
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
        if (length == 0) return 0
        checkActive()
        val count = input.read(buffer, offset, minOf(length, limit - consumed + 1))
        if (count > 0) account(count)
        return count
    }

    override fun available(): Int = minOf(input.available(), limit - consumed)

    override fun close() = input.close()

    private fun account(count: Int) {
        if (count > limit - consumed) throw IOException("Attachment draft record exceeds its byte limit")
        consumed += count
    }
}

private class BoundedDraftOutputStream(
    private val output: OutputStream,
    private val limit: Int,
    private val checkActive: () -> Unit
) : OutputStream() {
    private var written = 0

    override fun write(value: Int) {
        checkCapacity(1)
        output.write(value)
        written++
    }

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        require(offset >= 0 && length >= 0 && offset <= buffer.size - length)
        checkCapacity(length)
        output.write(buffer, offset, length)
        written += length
    }

    override fun flush() = output.flush()

    override fun close() = output.close()

    private fun checkCapacity(count: Int) {
        checkActive()
        if (count > limit - written) throw IOException("Attachment draft record exceeds its byte limit")
    }
}

private fun draftDirectory(context: Context): File {
    val noBackup = context.noBackupFilesDir
    val parent = noBackup.parentFile ?: throw IOException("Attachment draft private parent directory is missing")
    return File(File(parent.canonicalFile, noBackup.name), "chat_attachment_drafts")
}

private fun validateKey(key: AttachmentDraftKey) {
    validateText(key.sessionId, MAX_SESSION_CHARS, "sessionId", allowEmpty = false)
    validateText(key.workspacePath, MAX_PATH_CHARS, "workspacePath", allowEmpty = false)
    validateText(key.sourceIdentity, MAX_SOURCE_CHARS, "sourceIdentity", allowEmpty = false)
}

private fun validateItems(items: List<AttachmentDraftItem>) {
    require(items.size <= MAX_ITEMS) { "Too many attachment draft items" }
    val ids = HashSet<String>(items.size)
    items.forEach { item ->
        validateItemId(item.id)
        require(ids.add(item.id)) { "Duplicate attachment draft item ID" }
        val attachment = item.attachment
        validateText(attachment.fileName, MAX_FILENAME_CHARS, "fileName", allowEmpty = false)
        validateText(attachment.containerPath, MAX_PATH_CHARS, "containerPath")
        validateText(attachment.localPath, MAX_PATH_CHARS, "localPath")
        validateMimeType(attachment.mimeType)
        require(attachment.sizeBytes >= 0) { "Attachment source size must not be negative" }
        if (attachment.isImage) {
            require(attachment.sizeBytes <= MAX_IMAGE_SOURCE_BYTES) { "Attachment image source exceeds 40 MiB" }
            require(attachment.mimeType in IMAGE_MIME_TYPES) { "Unsupported attachment image MIME type" }
        }
        item.image?.let { image ->
            require(attachment.isImage) { "A non-image attachment cannot contain an image payload" }
            validateMimeType(image.mimeType)
            require(image.mimeType in IMAGE_MIME_TYPES) { "Unsupported attachment image MIME type" }
            validateText(image.path, MAX_PATH_CHARS, "image.path")
            validateImageData(image.base64Data)
        }
    }
}

private fun snapshotItemIds(itemIds: Set<String>): Set<String> {
    val ids = itemIds.take(MAX_ITEMS + 1)
    require(ids.size <= MAX_ITEMS) { "Too many accepted attachment draft item IDs" }
    ids.forEach(::validateItemId)
    return Collections.unmodifiableSet(LinkedHashSet(ids))
}

private fun validateItemId(id: String) {
    require(id.length == MAX_ITEM_ID_CHARS && ITEM_ID.matches(id) && UUID.fromString(id).toString() == id) {
        "Invalid attachment draft item UUID"
    }
}

private fun validateMimeType(value: String) {
    validateText(value, MAX_MIME_CHARS, "mimeType", allowEmpty = false)
    require(MIME_TYPE.matches(value)) { "Invalid attachment MIME type" }
}

private fun validateImageData(value: String) {
    require(value.isNotEmpty() && value.length <= MAX_BASE64_CHARS && value.length % 4 == 0) {
        "Invalid attachment image Base64 length"
    }
    val padding = when {
        value.endsWith("==") -> 2
        value.endsWith('=') -> 1
        else -> 0
    }
    val decodedSize = value.length / 4 * 3 - padding
    require(decodedSize in 1..MAX_IMAGE_BYTES) { "Attachment image payload exceeds 5 MiB" }
    val contentLength = value.length - padding
    for (index in 0 until contentLength) {
        require(base64Value(value[index]) >= 0) { "Invalid attachment image Base64 data" }
    }
    val last = base64Value(value[contentLength - 1])
    require((padding != 2 || (last and 15) == 0) && (padding != 1 || (last and 3) == 0)) {
        "Invalid attachment image Base64 padding"
    }
    val decoded = Base64.getDecoder().decode(value)
    require(decoded.size == decodedSize && decoded.size <= MAX_IMAGE_BYTES) { "Invalid attachment image payload size" }
}

private fun base64Value(value: Char): Int = when (value) {
    in 'A'..'Z' -> value - 'A'
    in 'a'..'z' -> value - 'a' + 26
    in '0'..'9' -> value - '0' + 52
    '+' -> 62
    '/' -> 63
    else -> -1
}

private fun validateText(value: String, maximum: Int, field: String, allowEmpty: Boolean = true) {
    require(value.length <= maximum && (allowEmpty || value.isNotBlank())) { "Invalid attachment draft $field length" }
    var index = 0
    while (index < value.length) {
        val character = value[index]
        require(character != '\u0000') { "Invalid attachment draft $field character" }
        if (Character.isHighSurrogate(character)) {
            require(index + 1 < value.length && Character.isLowSurrogate(value[index + 1])) {
                "Invalid attachment draft $field Unicode"
            }
            index += 2
        } else {
            require(!Character.isLowSurrogate(character)) { "Invalid attachment draft $field Unicode" }
            index++
        }
    }
}

private const val VERSION = 1
private const val MAX_ITEMS = 8
private const val MAX_ITEM_ID_CHARS = 36
private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
private const val MAX_IMAGE_SOURCE_BYTES = 40L * 1024 * 1024
private const val MAX_BASE64_CHARS = ((MAX_IMAGE_BYTES + 2) / 3) * 4
private const val MAX_SESSION_CHARS = 512
private const val MAX_SOURCE_CHARS = 8192
private const val MAX_FILENAME_CHARS = 4096
private const val MAX_PATH_CHARS = 16384
private const val MAX_MIME_CHARS = 256
private const val MAX_KEY_BYTES = 6 * (MAX_SESSION_CHARS + MAX_PATH_CHARS + MAX_SOURCE_CHARS) + 512
private const val MAX_ITEM_METADATA_BYTES =
    6 * (MAX_ITEM_ID_CHARS + MAX_FILENAME_CHARS + 3 * MAX_PATH_CHARS + 2 * MAX_MIME_CHARS) + 1024
private const val MAX_RECORD_BYTES = MAX_KEY_BYTES + MAX_ITEMS * (MAX_BASE64_CHARS + MAX_ITEM_METADATA_BYTES) + 1024
private val IMAGE_MIME_TYPES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")
private val MIME_TYPE = Regex("[A-Za-z0-9!#$%&'+.^_`|~-]+/[A-Za-z0-9!#$%&'+.^_`|~-]+")
private val ITEM_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
private val RECORD_NAME = Regex("[0-9a-f]{64}\\.json")
private val TEMPORARY_NAME = Regex("[0-9a-f]{64}\\.[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.tmp")
