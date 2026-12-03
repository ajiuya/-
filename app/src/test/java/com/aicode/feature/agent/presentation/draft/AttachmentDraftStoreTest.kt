package com.aicode.feature.agent.presentation.draft

import android.content.Context
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.presentation.AgentAttachment
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.channels.SeekableByteChannel
import java.nio.file.AccessMode
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.CopyOption
import java.nio.file.DirectoryStream
import java.nio.file.FileSystem
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.PathMatcher
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.attribute.UserPrincipalLookupService
import java.nio.file.spi.FileSystemProvider
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AttachmentDraftStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    private val key = AttachmentDraftKey(
        sessionId = "chat/../session",
        workspacePath = "/workspace/项目",
        sourceIdentity = "local:instance-1:revision-2"
    )

    @Test
    fun metadataAndImageRoundTripAcrossStoreInstancesWithoutOpeningOriginalFiles() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val original = temporary.newFile("original.pdf").apply { writeText("external original fixture") }
        val preview = temporary.newFile("preview.png").apply { writeText("external preview fixture") }
        val ordinary = fileItem().copy(attachment = fileItem().attachment.copy(
            fileName = "报告 \"quoted\"\n📎.pdf",
            localPath = original.absolutePath,
            sizeBytes = Long.MAX_VALUE
        ))
        val image = imageItem().copy(
            attachment = imageItem().attachment.copy(localPath = preview.absolutePath),
            image = imageItem().image!!.copy(path = "/different/image/payload/path")
        )
        val absentOriginal = fileItem("absent").copy(attachment = fileItem("absent").attachment.copy(
            localPath = File(temporary.root, "never-open-this").absolutePath
        ))
        val items = listOf(ordinary, image, absentOriginal)

        AttachmentDraftStore(directory).write(key, items)
        val restoredKey = AttachmentDraftKey(key.sessionId, key.workspacePath, key.sourceIdentity)
        val restored = AttachmentDraftStore(directory).read(restoredKey)

        assertEquals(items, restored)
        val persistedKey = Json.parseToJsonElement(record(directory, restoredKey).readText()).jsonObject.getValue("key").jsonObject
        assertEquals(setOf("sessionId", "workspacePath", "sourceIdentity"), persistedKey.keys)
        assertArrayEquals(imageBytes(), Base64.getDecoder().decode(restored[1].image!!.base64Data))
        assertEquals("external original fixture", original.readText())
        assertEquals("external preview fixture", preview.readText())
        assertFalse(File(absentOriginal.attachment.localPath).exists())
        val session = directory.listFiles()!!.single()
        assertTrue(session.name.matches(Regex("[0-9a-f]{64}")))
        assertTrue(session.listFiles()!!.single().name.matches(Regex("[0-9a-f]{64}\\.json")))
        assertFalse(directory.resolve("chat").exists())
    }

    @Test
    fun injectableConstructorUsesOnlyTheNoBackupDraftDirectory() = runBlocking {
        val noBackup = temporary.newFolder("no-backup")
        val context = mockk<Context>()
        every { context.noBackupFilesDir } returns noBackup

        AttachmentDraftStore(context).write(key, listOf(fileItem()))

        val directory = File(noBackup, "chat_attachment_drafts")
        assertTrue(directory.isDirectory)
        assertEquals(listOf(fileItem()), AttachmentDraftStore(directory).read(key))
        assertEquals(listOf(directory), noBackup.listFiles()!!.toList())
    }

    @Test
    fun injectableConstructorResolvesFrameworkParentAliasesButRejectsALinkedNoBackupDirectory() = runBlocking {
        val privateDirectory = temporary.newFolder("app-private")
        val noBackup = File(privateDirectory, "no-backup").apply { mkdir() }
        val alias = File(temporary.root, "framework-user-alias")
        Files.createSymbolicLink(alias.toPath(), privateDirectory.toPath())
        val context = mockk<Context>()
        every { context.noBackupFilesDir } returns File(alias, "no-backup")

        AttachmentDraftStore(context).write(key, listOf(fileItem()))

        assertEquals(listOf(fileItem()), AttachmentDraftStore(File(noBackup, "chat_attachment_drafts")).read(key))
        val external = temporary.newFolder("outside-no-backup")
        val fixture = File(external, "keep.txt").apply { writeText("outside fixture") }
        val linkedNoBackup = File(privateDirectory, "linked-no-backup")
        Files.createSymbolicLink(linkedNoBackup.toPath(), external.toPath())
        every { context.noBackupFilesDir } returns linkedNoBackup
        assertAllOperationsRejectUnsafeBoundary(AttachmentDraftStore(context))
        assertEquals("outside fixture", fixture.readText())
        assertEquals(listOf(fixture), external.listFiles()!!.toList())
    }

    @Test
    fun imageWithoutHistoricalPayloadKeepsAllMetadataAndOtherItems() = runBlocking {
        val store = AttachmentDraftStore(temporary.newFolder("drafts"))
        val uncached = imageItem().copy(image = null, id = itemId("uncached"))
        val items = listOf(fileItem("before"), uncached, imageItem(), fileItem("after"))

        store.write(key, items)

        assertEquals(items, store.read(key))
        assertTrue(store.read(key)[1].attachment.isImage)
    }

    @Test
    fun allStableSourceWorkspaceAndSessionComponentsAreIsolated() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val keys = listOf(
            key,
            key.copy(sourceIdentity = "ssh:profile-2:host-key-1"),
            key.copy(workspacePath = "/workspace/another"),
            key.copy(sourceIdentity = "local:instance-2:revision-2"),
            key.copy(sourceIdentity = "chroot:instance-1:rootfs-identity"),
            key.copy(sourceIdentity = "ssh:profile-2:host-key-2"),
            key.copy(sessionId = "other-session")
        )
        keys.forEachIndexed { index, draftKey -> store.write(draftKey, listOf(fileItem("item-$index"))) }
        val reopened = AttachmentDraftStore(directory)

        keys.forEachIndexed { index, draftKey ->
            assertEquals(listOf(fileItem("item-$index")), reopened.read(draftKey))
        }
        assertEquals(2, directory.listFiles()!!.size)
        assertEquals(6, session(directory, key).listFiles()!!.size)
        assertNotEquals(record(directory, key).name, record(directory, keys[4]).name)
        assertNotEquals(record(directory, keys[4]).name, record(directory, keys[5]).name)
    }

    @Test
    fun clearRemovesOnlyTheKeyAndItsOwnedTemporariesAndNeverExternalFiles() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val external = temporary.newFile("outside-source").apply { writeText("original") }
        val store = AttachmentDraftStore(directory)
        val current = fileItem().copy(attachment = fileItem().attachment.copy(localPath = external.absolutePath))
        val other = key.copy(sourceIdentity = "other-source")
        val otherSession = key.copy(sessionId = "other-session")
        store.write(key, listOf(current))
        store.write(other, listOf(fileItem("other")))
        store.write(otherSession, listOf(fileItem("other-session")))
        val ownedTemporary = ownedTemporary(directory, key).apply { writeText("unfinished") }
        val otherTemporary = ownedTemporary(directory, other).apply { writeText("other unfinished") }
        val unowned = File(session(directory, key), "unowned.txt").apply { writeText("keep") }

        store.write(key, emptyList())

        assertTrue(store.read(key).isEmpty())
        assertFalse(ownedTemporary.exists())
        assertEquals(listOf(fileItem("other")), store.read(other))
        assertEquals(listOf(fileItem("other-session")), store.read(otherSession))
        assertEquals("other unfinished", otherTemporary.readText())
        assertEquals("original", external.readText())
        assertEquals("keep", unowned.readText())
    }

    @Test
    fun removeSessionDeletesAllOwnedSourcesButKeepsOtherSessionsAndUnownedEntries() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val external = temporary.newFile("provider-cache").apply { writeText("provider fixture") }
        val store = AttachmentDraftStore(directory)
        val otherSource = key.copy(sourceIdentity = "ssh:profile-2")
        val otherWorkspace = key.copy(workspacePath = "/other")
        val otherSession = key.copy(sessionId = "other-session")
        listOf(key, otherSource, otherWorkspace).forEach { draftKey ->
            store.write(draftKey, listOf(fileItem().copy(
                attachment = fileItem().attachment.copy(localPath = external.absolutePath)
            )))
        }
        store.write(otherSession, listOf(imageItem()))
        val unfinished = ownedTemporary(directory, key).apply { writeText("unfinished") }
        val unowned = File(session(directory, key), "not-a-record.json").apply { writeText("keep") }
        val nested = File(session(directory, key), "unowned-directory").apply { mkdir() }
        val nestedFile = File(nested, "keep.txt").apply { writeText("nested fixture") }

        store.removeSession(key.sessionId)

        listOf(key, otherSource, otherWorkspace).forEach { assertTrue(store.read(it).isEmpty()) }
        assertFalse(unfinished.exists())
        assertEquals(listOf(imageItem()), store.read(otherSession))
        assertEquals("provider fixture", external.readText())
        assertEquals("keep", unowned.readText())
        assertEquals("nested fixture", nestedFile.readText())
    }

    @Test
    fun removeSessionRemovesItsEmptyOwnedDirectoryAndIsIdempotent() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        store.write(key, listOf(fileItem()))
        ownedTemporary(directory, key).writeText("unfinished")

        store.removeSession(key.sessionId)
        store.removeSession(key.sessionId)

        assertFalse(session(directory, key).exists())
        assertTrue(directory.exists())
        assertTrue(store.read(key).isEmpty())
    }

    @Test
    fun missingRecordsReturnEmptyAndReadOrEmptyWriteDoNotCreateDirectories() = runBlocking {
        val directory = File(temporary.root, "not-created")
        val store = AttachmentDraftStore(directory)

        assertTrue(store.read(key).isEmpty())
        store.write(key, emptyList())
        store.removeSession(key.sessionId)
        assertFalse(directory.exists())
        assertEquals(emptyList<AttachmentDraftItem>(), store.read(key.copy(sessionId = "unknown")))
    }

    @Test
    fun emptyWriteCanExplicitlyDiscardACorruptRecord() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        store.write(key, listOf(fileItem()))
        record(directory, key).writeText("{corrupt")

        store.write(key, emptyList())

        assertTrue(store.read(key).isEmpty())
    }

    @Test
    fun eightMaximumImagePayloadsFitTheDerivedRecordLimit() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val image = imageItem(ByteArray(5 * 1024 * 1024) { (it % 251).toByte() })
        val items = List(8) { index ->
            image.copy(attachment = image.attachment.copy(fileName = "image-$index.png"), id = itemId("maximum-image-$index"))
        }
        val store = AttachmentDraftStore(directory)

        store.write(key, items)

        assertTrue(record(directory, key).length() > 53L * 1024 * 1024)
        assertEquals(items, AttachmentDraftStore(directory).read(key))
    }

    @Test
    fun invalidInputsFailBeforeReplacingThePreviousRecord() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val previous = listOf(fileItem("previous"))
        store.write(key, previous)
        val target = record(directory, key)
        val saved = target.readBytes()
        val image = imageItem()
        val attachment = image.attachment
        val invalidPayloads = listOf(
            image.copy(image = image.image!!.copy(base64Data = Base64.getEncoder().encodeToString(ByteArray(5 * 1024 * 1024 + 1)))),
            image.copy(attachment = attachment.copy(sizeBytes = 40L * 1024 * 1024 + 1)),
            image.copy(attachment = attachment.copy(sizeBytes = -1)),
            image.copy(image = image.image!!.copy(base64Data = "")),
            image.copy(image = image.image!!.copy(base64Data = "Zg")),
            image.copy(image = image.image!!.copy(base64Data = "Zm9v\n")),
            image.copy(image = image.image!!.copy(base64Data = "====")),
            image.copy(image = image.image!!.copy(base64Data = "Zh==")),
            image.copy(image = image.image!!.copy(base64Data = "Zm9=")),
            image.copy(image = image.image!!.copy(base64Data = "AA-=")),
            image.copy(image = image.image!!.copy(base64Data = "AA=A")),
            image.copy(image = image.image!!.copy(mimeType = "text/plain")),
            image.copy(attachment = attachment.copy(mimeType = "image/svg+xml")),
            image.copy(attachment = attachment.copy(isImage = false)),
            fileItem().copy(attachment = fileItem().attachment.copy(sizeBytes = -1)),
            fileItem().copy(attachment = fileItem().attachment.copy(mimeType = "text/plain\r\nheader:value")),
            fileItem().copy(attachment = fileItem().attachment.copy(fileName = "")),
            fileItem().copy(attachment = fileItem().attachment.copy(fileName = "x".repeat(4097))),
            fileItem().copy(attachment = fileItem().attachment.copy(containerPath = "x".repeat(16385))),
            fileItem().copy(attachment = fileItem().attachment.copy(localPath = "x".repeat(16385))),
            fileItem().copy(attachment = fileItem().attachment.copy(mimeType = "x".repeat(257) + "/pdf")),
            fileItem().copy(attachment = fileItem().attachment.copy(fileName = "bad\u0000name")),
            image.copy(image = image.image!!.copy(path = "x".repeat(16385)))
        )
        invalidPayloads.forEachIndexed { index, invalid ->
            assertThrows("invalid item $index", IllegalArgumentException::class.java) {
                runBlocking { store.write(key, listOf(invalid)) }
            }
            assertArrayEquals("invalid item $index must leave the old record", saved, target.readBytes())
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { store.write(key, List(9) { fileItem() }) }
        }
        assertArrayEquals(saved, target.readBytes())
        assertEquals(previous, store.read(key))
        assertEquals(1, session(directory, key).listFiles()!!.size)
    }

    @Test
    fun fortyMiBImageSourceAndZeroSourceSizeRemainDistinctFromFiveMiBPayloadLimit() = runBlocking {
        val store = AttachmentDraftStore(temporary.newFolder("drafts"))
        val image = imageItem()
        val items = listOf(
            image.copy(attachment = image.attachment.copy(sizeBytes = 40L * 1024 * 1024), id = itemId("maximum-source")),
            image.copy(attachment = image.attachment.copy(sizeBytes = 0), id = itemId("zero-source")),
            fileItem().copy(attachment = fileItem().attachment.copy(sizeBytes = Long.MAX_VALUE))
        )

        store.write(key, items)

        assertEquals(items, store.read(key))
    }

    @Test
    fun allKeyAndMetadataStringsAreBoundedWithoutNormalizingIdentityOrPaths() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val invalidKeys = listOf(
            key.copy(sessionId = ""),
            key.copy(sessionId = "x".repeat(513)),
            key.copy(workspacePath = ""),
            key.copy(workspacePath = "x".repeat(16385)),
            key.copy(workspacePath = "bad\u0000path"),
            key.copy(sourceIdentity = ""),
            key.copy(sourceIdentity = "x".repeat(8193)),
            key.copy(sourceIdentity = "bad\u0000identity"),
            key.copy(sourceIdentity = "bad\uD800identity")
        )
        invalidKeys.forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { runBlocking { store.read(invalid) } }
            assertThrows(IllegalArgumentException::class.java) { runBlocking { store.write(invalid, listOf(fileItem())) } }
        }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { store.removeSession("x".repeat(513)) } }
        assertTrue(directory.listFiles()!!.isEmpty())
        val literal = key.copy(workspacePath = "/workspace/../literal", sourceIdentity = "space : literal ")
        val item = fileItem().copy(attachment = fileItem().attachment.copy(
            containerPath = "../literal\ncontainer", localPath = "../literal\nlocal"
        ))

        store.write(literal, listOf(item))

        assertEquals(listOf(item), store.read(literal))
        assertTrue(store.read(literal.copy(workspacePath = "/literal")).isEmpty())
    }

    @Test
    fun corruptRecordThrowsOnReadAndCannotBeReplacedByANonemptyWrite() = runBlocking<Unit> {
        assertUnreadableRecordCannotBeOverwritten("{broken", SerializationException::class.java)
    }

    @Test
    fun emptyPersistedRecordIsCorruptRatherThanAnAbsentDraft() = runBlocking<Unit> {
        val saved = savedRecord()
        val serialized = JsonObject(saved + ("items" to JsonArray(emptyList()))).toString()
        assertUnreadableRecordCannotBeOverwritten(serialized, IOException::class.java)
    }

    @Test
    fun unknownVersionThrowsOnReadAndCannotBeReplacedByANonemptyWrite() = runBlocking<Unit> {
        val serialized = savedRecord().let { JsonObject(it + ("version" to JsonPrimitive(2))).toString() }
        assertUnreadableRecordCannotBeOverwritten(serialized, IOException::class.java)
    }

    @Test
    fun mismatchedFullKeyThrowsOnReadAndCannotBeReplacedByANonemptyWrite() = runBlocking {
        for (field in listOf("sessionId", "workspacePath", "sourceIdentity")) {
            val saved = savedRecord()
            val mismatched = JsonObject(saved.getValue("key").jsonObject + (field to JsonPrimitive("wrong-value")))
            val serialized = JsonObject(saved + ("key" to mismatched)).toString()
            assertUnreadableRecordCannotBeOverwritten(serialized, IOException::class.java)
        }
    }

    @Test
    fun oversizedSparseRecordThrowsOnReadAndWriteWithoutTruncation() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        store.write(key, listOf(fileItem()))
        val target = record(directory, key)
        target.writeText("oversized record sentinel")
        val length = 80L * 1024 * 1024
        RandomAccessFile(target, "rw").use { it.setLength(length) }

        assertThrows(IOException::class.java) { runBlocking { store.read(key) } }
        assertThrows(IOException::class.java) { runBlocking { store.write(key, listOf(fileItem("replacement"))) } }

        assertEquals(length, target.length())
        val prefix = target.inputStream().use { input -> ByteArray(25).also { input.read(it) } }
        assertEquals("oversized record sentinel", prefix.toString(Charsets.UTF_8))
        assertEquals(1, session(directory, key).listFiles()!!.size)
    }

    @Test
    fun decoderRejectsTheNinthItemBeforeTryingToDecodeItsContents() = runBlocking {
        val saved = savedRecord()
        val item = saved.getValue("items").jsonArray.single()
        val serialized = JsonObject(saved + ("items" to JsonArray(List(8) { item } + JsonPrimitive("not an item")))).toString()
        val failure = assertUnreadableRecordCannotBeOverwritten(serialized, SerializationException::class.java)

        assertTrue(failure.message!!.contains("Too many attachment draft items"))
    }

    @Test
    fun persistedInvalidMetadataAndImagePayloadsAreRejectedWithoutRepairingTheRecord() = runBlocking {
        val saved = savedRecord(imageItem())
        val item = saved.getValue("items").jsonArray.single().jsonObject
        val attachment = item.getValue("attachment").jsonObject
        val image = item.getValue("image").jsonObject
        val malformedItems = listOf(
            JsonObject(item + ("attachment" to JsonObject(attachment + ("sizeBytes" to JsonPrimitive(-1))))),
            JsonObject(item + ("attachment" to JsonObject(attachment + ("localPath" to JsonPrimitive("x".repeat(16385)))))),
            JsonObject(item + ("attachment" to JsonObject(attachment + ("isImage" to JsonPrimitive(false))))),
            JsonObject(item + ("image" to JsonObject(image + ("base64Data" to JsonPrimitive("bad!")))))
        )
        malformedItems.forEach { malformed ->
            val serialized = JsonObject(saved + ("items" to JsonArray(listOf(malformed)))).toString()
            assertUnreadableRecordCannotBeOverwritten(serialized, IllegalArgumentException::class.java)
        }
    }

    @Test
    fun streamByteLimitStillAppliesWhenRecordGrowsAfterTheInitialSizeCheck() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        store.write(key, listOf(fileItem()))
        val target = record(directory, key)
        val valid = target.readBytes()
        val delivered = AtomicInteger()
        val excessiveInput = object : InputStream() {
            private var position = 0
            private val trailingBytes = 80 * 1024 * 1024
            override fun read(): Int {
                if (position < valid.size) return valid[position++].toInt() and 0xff
                if (position >= valid.size + trailingBytes) return -1
                position++
                delivered.incrementAndGet()
                return ' '.code
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (position < valid.size) {
                    val count = minOf(length, valid.size - position)
                    valid.copyInto(buffer, offset, position, position + count)
                    position += count
                    return count
                }
                val count = minOf(length, valid.size + trailingBytes - position)
                if (count == 0) return -1
                buffer.fill(' '.code.toByte(), offset, offset + count)
                position += count
                delivered.addAndGet(count)
                return count
            }
        }
        operations.openInput = { path -> if (path == target.toPath()) excessiveInput else null }
        try {

            assertThrows(IOException::class.java) { runBlocking { store.read(key) } }
        } finally {
            operations.reset()
        }

        assertTrue("The stream must stop before consuming the oversized record", delivered.get() < 60 * 1024 * 1024)
        assertArrayEquals(valid, target.readBytes())
    }

    @Test
    fun atomicMoveFailurePropagatesAndPreservesThePreviousRecord() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        val previous = listOf(fileItem("previous"), imageItem())
        store.write(key, previous)
        val target = record(directory, key)
        val saved = target.readBytes()
        val failure = AtomicMoveNotSupportedException("staged", "record", "injected atomic move failure")
        operations.beforeMove = { _, path, options ->
            if (path == target.toPath()) {
                assertArrayEquals(arrayOf<CopyOption>(ATOMIC_MOVE, REPLACE_EXISTING), options)
                throw failure
            }
        }
        try {
            val thrown = assertThrows(AtomicMoveNotSupportedException::class.java) {
                runBlocking { store.write(key, listOf(fileItem("replacement"))) }
            }
            assertEquals(failure, thrown)
        } finally {
            operations.reset()
        }

        assertArrayEquals(saved, target.readBytes())
        assertEquals(previous, AttachmentDraftStore(directory).read(key))
        assertEquals(listOf(target), session(directory, key).listFiles()!!.toList())
    }

    @Test
    fun deleteFailureIsReportedAndLeavesTheRecordAvailable() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        store.write(key, listOf(fileItem()))
        val target = record(directory, key)
        val failure = FileSystemException("record", null, "injected delete failure")
        operations.beforeDelete = { path -> if (path == target.toPath()) throw failure }
        try {
            assertEquals(failure, assertThrows(FileSystemException::class.java) {
                runBlocking { store.write(key, emptyList()) }
            })
            assertEquals(failure, assertThrows(FileSystemException::class.java) {
                runBlocking { store.removeSession(key.sessionId) }
            })
        } finally {
            operations.reset()
        }

        assertEquals(listOf(fileItem()), store.read(key))
    }

    @Test
    fun concurrentCallsOnOneStoreNeverPublishTornRecordsOrLeaveTemporaries() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val items = (0 until 12).map { listOf(fileItem("item-$it"), imageItem()) }

        items.map { value -> async(Dispatchers.Default) { store.write(key, value) } }.awaitAll()

        assertTrue(store.read(key) in items)
        assertEquals(1, session(directory, key).listFiles()!!.size)
    }

    @Test
    fun readAndClearWaitForAnInFlightAtomicWrite() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        store.write(key, listOf(fileItem("previous")))
        val target = record(directory, key).toPath()
        val enteredMove = CountDownLatch(1)
        val releaseMove = CountDownLatch(1)
        val replacement = listOf(fileItem("replacement"))
        operations.beforeMove = { _, path, _ ->
            if (path == target) {
                enteredMove.countDown()
                check(releaseMove.await(5, TimeUnit.SECONDS)) { "The write was not released" }
            }
        }
        try {
            val writing = async(Dispatchers.Default) { store.write(key, replacement) }
            try {
                assertTrue(enteredMove.await(5, TimeUnit.SECONDS))
                val reading = async(Dispatchers.Default) { store.read(key) }
                val clearing = async(Dispatchers.Default) { store.write(key, emptyList()) }
                assertFalse(reading.isCompleted)
                assertFalse(clearing.isCompleted)
                releaseMove.countDown()
                writing.await()
                val restored = reading.await()
                clearing.await()
                assertTrue(restored.isEmpty() || restored == replacement)
            } finally {
                releaseMove.countDown()
            }
        } finally {
            operations.reset()
        }
        assertTrue(store.read(key).isEmpty())
    }

    @Test
    fun rootAndAncestorSymlinksAreRejectedWithoutTouchingTheirTargets() = runBlocking {
        val external = temporary.newFolder("outside")
        val fixture = File(external, "keep.txt").apply { writeText("external fixture") }
        val rootLink = File(temporary.root, "draft-root-link")
        Files.createSymbolicLink(rootLink.toPath(), external.toPath())
        val parentLink = File(temporary.root, "draft-parent-link")
        Files.createSymbolicLink(parentLink.toPath(), external.toPath())
        for (directory in listOf(rootLink, File(parentLink, "drafts"))) {
            val store = AttachmentDraftStore(directory)
            assertAllOperationsRejectUnsafeBoundary(store)
        }

        assertEquals("external fixture", fixture.readText())
        assertEquals(listOf(fixture), external.listFiles()!!.toList())
        assertTrue(Files.isSymbolicLink(rootLink.toPath()))
        assertTrue(Files.isSymbolicLink(parentLink.toPath()))
    }

    @Test
    fun hashedSessionSymlinkIsRejectedWithoutReadingOrRemovingOutsideFiles() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val external = temporary.newFolder("outside")
        val fixture = File(external, "keep.txt").apply { writeText("outside fixture") }
        val session = session(directory, key)
        Files.createSymbolicLink(session.toPath(), external.toPath())

        assertAllOperationsRejectUnsafeBoundary(AttachmentDraftStore(directory))

        assertEquals("outside fixture", fixture.readText())
        assertEquals(listOf(fixture), external.listFiles()!!.toList())
        assertTrue(Files.isSymbolicLink(session.toPath()))
    }

    @Test
    fun recordSymlinkIncludingADanglingOneIsRejectedAndNeverUnlinked() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val external = temporary.newFile("outside-record").apply { writeText("not a draft") }
        val store = AttachmentDraftStore(directory)
        store.write(key, listOf(fileItem()))
        val target = record(directory, key)
        Files.delete(target.toPath())
        Files.createSymbolicLink(target.toPath(), external.toPath())

        assertAllOperationsRejectUnsafeBoundary(store)
        assertEquals("not a draft", external.readText())
        assertTrue(Files.isSymbolicLink(target.toPath()))
        Files.delete(target.toPath())
        val absent = File(temporary.root, "absent-target")
        Files.createSymbolicLink(target.toPath(), absent.toPath())
        assertAllOperationsRejectUnsafeBoundary(store)
        assertTrue(Files.isSymbolicLink(target.toPath()))
        assertFalse(absent.exists())
    }

    @Test
    fun ownedTemporarySymlinkBlocksCleanupWhileUnownedSymlinksAreLeftAlone() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val external = temporary.newFile("outside").apply { writeText("keep original") }
        val store = AttachmentDraftStore(directory)
        store.write(key, listOf(fileItem()))
        val owned = ownedTemporary(directory, key)
        Files.createSymbolicLink(owned.toPath(), external.toPath())
        val unowned = File(session(directory, key), "unknown-link")
        Files.createSymbolicLink(unowned.toPath(), external.toPath())

        assertThrows(IOException::class.java) { runBlocking { store.write(key, emptyList()) } }
        assertThrows(IOException::class.java) { runBlocking { store.removeSession(key.sessionId) } }
        assertEquals(listOf(fileItem()), store.read(key))
        assertTrue(Files.isSymbolicLink(owned.toPath()))
        Files.delete(owned.toPath())
        store.removeSession(key.sessionId)

        assertTrue(store.read(key).isEmpty())
        assertEquals("keep original", external.readText())
        assertTrue(Files.isSymbolicLink(unowned.toPath()))
    }

    @Test
    fun acceptedIdsRemoveOnlyTheSentInstancesAndSurviveANewStoreInstance() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val sent = fileItem("same-path")
        val laterAtSamePath = sent.copy(id = itemId("same-path-new-selection"))
        val later = fileItem("later")
        val otherSource = key.copy(sourceIdentity = "other-source")
        store.write(key, listOf(sent))
        store.write(key, listOf(sent, laterAtSamePath, later))
        store.write(otherSource, listOf(sent))
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { store.accepted.first() }
        try {
            val remainingIds = store.removeAccepted(key, setOf(sent.id))
            val acceptance = withTimeout(5000) { awaiting.await() }

            assertEquals(setOf(laterAtSamePath.id, later.id), remainingIds)
            assertThrows(UnsupportedOperationException::class.java) {
                (remainingIds as MutableSet<String>).add(sent.id)
            }
            assertEquals(AttachmentDraftAcceptance(key, setOf(sent.id)), acceptance)
            assertEquals(listOf(laterAtSamePath, later), AttachmentDraftStore(directory).read(key))
            assertEquals(listOf(sent), store.read(otherSource))
            assertEquals(laterAtSamePath.attachment, sent.attachment)
            assertNotEquals(laterAtSamePath.id, sent.id)
        } finally {
            awaiting.cancelAndJoin()
        }
    }

    @Test
    fun acceptingTheLastItemDeletesOnlyItsOwnRecordAndOwnedTemporaries() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val sent = fileItem("sent")
        val other = key.copy(sourceIdentity = "other-source")
        store.write(key, listOf(sent))
        store.write(other, listOf(sent))
        val unfinished = ownedTemporary(directory, key).apply { writeText("unfinished") }
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { store.accepted.first() }
        try {
            assertTrue(store.removeAccepted(key, setOf(sent.id)).isEmpty())
            assertEquals(setOf(sent.id), withTimeout(5000) { awaiting.await() }.itemIds)

            assertFalse(record(directory, key).exists())
            assertFalse(unfinished.exists())
            assertEquals(listOf(sent), store.read(other))
        } finally {
            awaiting.cancelAndJoin()
        }
    }

    @Test
    fun missingAcceptedIdsStillNotifyWithAnImmutableSnapshotAndBlockLaterStaleWrites() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val absent = fileItem("absent")
        val existing = fileItem("existing")
        val ids = linkedSetOf(absent.id)
        store.write(key, listOf(existing))
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { store.accepted.first() }
        try {
            assertEquals(setOf(existing.id), store.removeAccepted(key, ids))
            ids.clear()
            ids.add(existing.id)
            val acceptance = withTimeout(5000) { awaiting.await() }

            assertEquals(setOf(absent.id), acceptance.itemIds)
            assertThrows(UnsupportedOperationException::class.java) {
                (acceptance.itemIds as MutableSet<String>).add(existing.id)
            }
            store.write(key, listOf(absent, existing))
            assertEquals(listOf(existing), AttachmentDraftStore(directory).read(key))
        } finally {
            awaiting.cancelAndJoin()
        }
    }

    @Test
    fun acceptingAnAbsentRecordDoesNotCreateDirectoriesButPreventsTheAcceptedIdReturning() = runBlocking {
        val directory = File(temporary.root, "not-created")
        val store = AttachmentDraftStore(directory)
        val sent = fileItem("sent")
        val later = fileItem("later")
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { store.accepted.first() }
        try {
            assertTrue(store.removeAccepted(key, setOf(sent.id)).isEmpty())
            assertEquals(setOf(sent.id), withTimeout(5000) { awaiting.await() }.itemIds)
            assertFalse(directory.exists())
            store.write(key, listOf(sent, later))
            assertEquals(listOf(later), AttachmentDraftStore(directory).read(key))
        } finally {
            awaiting.cancelAndJoin()
        }
    }

    @Test
    fun acceptanceIsPublishedOnlyAfterTheAtomicCommit() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        val sent = fileItem("sent")
        val later = fileItem("later")
        store.write(key, listOf(sent, later))
        val target = record(directory, key).toPath()
        val enteredMove = CountDownLatch(1)
        val releaseMove = CountDownLatch(1)
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { store.accepted.first() }
        operations.beforeMove = { _, path, options ->
            if (path == target) {
                assertArrayEquals(arrayOf<CopyOption>(ATOMIC_MOVE, REPLACE_EXISTING), options)
                enteredMove.countDown()
                check(releaseMove.await(5, TimeUnit.SECONDS)) { "The acceptance was not released" }
            }
        }
        try {
            val accepting = async(Dispatchers.Default) { store.removeAccepted(key, setOf(sent.id)) }
            try {
                assertTrue(enteredMove.await(5, TimeUnit.SECONDS))
                assertFalse(awaiting.isCompleted)
                assertEquals(listOf(sent, later), AttachmentDraftStore(directory).read(key))
                releaseMove.countDown()
                assertEquals(setOf(sent.id), withTimeout(5000) { awaiting.await() }.itemIds)
                assertEquals(listOf(later), AttachmentDraftStore(directory).read(key))
                assertEquals(setOf(later.id), accepting.await())
            } finally {
                releaseMove.countDown()
            }
        } finally {
            operations.reset()
            awaiting.cancelAndJoin()
        }
    }

    @Test
    fun cancellationAfterAnAcceptanceCommitStillPublishesTheAcceptedIds() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        val sent = fileItem("sent")
        val later = fileItem("later")
        store.write(key, listOf(sent, later))
        val target = record(directory, key).toPath()
        val committed = CountDownLatch(1)
        val releaseMove = CountDownLatch(1)
        val awaiting = async(start = CoroutineStart.UNDISPATCHED) { store.accepted.first() }
        operations.afterMove = { _, path, options ->
            if (path == target) {
                assertArrayEquals(arrayOf<CopyOption>(ATOMIC_MOVE, REPLACE_EXISTING), options)
                committed.countDown()
                check(releaseMove.await(5, TimeUnit.SECONDS)) { "The committed acceptance was not released" }
            }
        }
        try {
            val accepting = async(Dispatchers.Default) { store.removeAccepted(key, setOf(sent.id)) }
            try {
                assertTrue(committed.await(5, TimeUnit.SECONDS))
                accepting.cancel()
                releaseMove.countDown()
                assertEquals(setOf(sent.id), withTimeout(5000) { awaiting.await() }.itemIds)
                accepting.join()
            } finally {
                releaseMove.countDown()
            }
        } finally {
            operations.reset()
            awaiting.cancelAndJoin()
        }
        assertEquals(listOf(later), AttachmentDraftStore(directory).read(key))
        store.write(key, listOf(sent, later))
        assertEquals(listOf(later), store.read(key))
    }

    @Test
    fun staleWriteQueuedBehindAcceptanceCannotReviveAnAcceptedUuid() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        val sent = fileItem("same-path")
        val newSelection = sent.copy(id = itemId("same-path-reselected"))
        val later = fileItem("later")
        store.write(key, listOf(sent, later))
        val target = record(directory, key).toPath()
        val enteredMove = CountDownLatch(1)
        val releaseMove = CountDownLatch(1)
        val moves = AtomicInteger()
        operations.beforeMove = { _, path, options ->
            if (path == target) {
                assertArrayEquals(arrayOf<CopyOption>(ATOMIC_MOVE, REPLACE_EXISTING), options)
                if (moves.incrementAndGet() == 1) {
                    enteredMove.countDown()
                    check(releaseMove.await(5, TimeUnit.SECONDS)) { "The acceptance was not released" }
                }
            }
        }
        try {
            val accepting = async(Dispatchers.Default) { store.removeAccepted(key, setOf(sent.id)) }
            try {
                assertTrue(enteredMove.await(5, TimeUnit.SECONDS))
                val staleWrite = async(start = CoroutineStart.UNDISPATCHED) {
                    store.write(key, listOf(sent, newSelection, later))
                }
                assertFalse(staleWrite.isCompleted)
                releaseMove.countDown()
                assertEquals(setOf(later.id), accepting.await())
                staleWrite.await()
            } finally {
                releaseMove.countDown()
            }
        } finally {
            operations.reset()
        }

        assertEquals(listOf(newSelection, later), AttachmentDraftStore(directory).read(key))
        store.write(key, listOf(sent))
        assertFalse(record(directory, key).exists())
    }

    @Test
    fun sessionDeletionBlocksAlreadyQueuedAndFutureNonemptyWritesButKeepsOtherSessions() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        val sent = fileItem("sent")
        val other = key.copy(sessionId = "other-session")
        store.write(key, listOf(sent))
        store.write(other, listOf(sent))
        val target = record(directory, key).toPath()
        val enteredDelete = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        operations.beforeDelete = { path ->
            if (path == target) {
                enteredDelete.countDown()
                check(releaseDelete.await(5, TimeUnit.SECONDS)) { "The deletion was not released" }
            }
        }
        try {
            val deleting = async(Dispatchers.Default) { store.removeSession(key.sessionId) }
            try {
                assertTrue(enteredDelete.await(5, TimeUnit.SECONDS))
                val staleWrite = async(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        store.write(key, listOf(sent))
                        false
                    } catch (_: CancellationException) {
                        true
                    }
                }
                assertFalse(staleWrite.isCompleted)
                releaseDelete.countDown()
                deleting.await()
                assertTrue(staleWrite.await())
            } finally {
                releaseDelete.countDown()
            }
        } finally {
            operations.reset()
        }

        assertThrows(CancellationException::class.java) { runBlocking { store.write(key, listOf(sent)) } }
        assertThrows(CancellationException::class.java) {
            runBlocking { store.write(key.copy(sourceIdentity = "later-source"), listOf(sent)) }
        }
        store.write(key, emptyList())
        assertTrue(store.removeAccepted(key, setOf(sent.id)).isEmpty())
        store.removeSession(key.sessionId)
        assertFalse(session(directory, key).exists())
        assertEquals(listOf(sent), store.read(other))
    }

    @Test
    fun removingAnAbsentSessionStillClosesItsLateWriteGate() = runBlocking {
        val directory = File(temporary.root, "not-created")
        val store = AttachmentDraftStore(directory)

        store.removeSession(key.sessionId)

        assertThrows(CancellationException::class.java) { runBlocking { store.write(key, listOf(fileItem())) } }
        assertFalse(directory.exists())
    }

    @Test
    fun failedAcceptanceReadKeepsTheRecordAndDoesNotPublishOrRememberIds() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val sent = fileItem("sent")
        val previous = listOf(sent, fileItem("later"))
        store.write(key, previous)
        val target = record(directory, key)
        val valid = target.readBytes()
        val corrupt = "{corrupt".toByteArray()
        target.writeBytes(corrupt)
        val events = AtomicInteger()
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            store.accepted.collect { events.incrementAndGet() }
        }
        try {
            assertThrows(SerializationException::class.java) { runBlocking { store.removeAccepted(key, setOf(sent.id)) } }
            assertArrayEquals(corrupt, target.readBytes())
            assertEquals(0, events.get())
            target.writeBytes(valid)
            store.write(key, previous)
            assertEquals(previous, store.read(key))
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun failedAcceptanceCommitKeepsTheRecordAndDoesNotPublishOrRememberIds() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        val sent = fileItem("sent")
        val previous = listOf(sent, fileItem("later"))
        store.write(key, previous)
        val target = record(directory, key)
        val valid = target.readBytes()
        val failure = AtomicMoveNotSupportedException("staged", "record", "injected acceptance failure")
        val events = AtomicInteger()
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            store.accepted.collect { events.incrementAndGet() }
        }
        try {
            operations.beforeMove = { _, path, options ->
                if (path == target.toPath()) {
                    assertArrayEquals(arrayOf<CopyOption>(ATOMIC_MOVE, REPLACE_EXISTING), options)
                    throw failure
                }
            }
            try {
                assertThrows(AtomicMoveNotSupportedException::class.java) {
                    runBlocking { store.removeAccepted(key, setOf(sent.id)) }
                }
            } finally {
                operations.reset()
            }
            assertArrayEquals(valid, target.readBytes())
            assertEquals(0, events.get())
            store.write(key, previous)
            assertEquals(previous, store.read(key))
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun acceptanceReadAndDeleteIoFailuresDoNotPublishOrRememberIds() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val operations = DraftFileOperations(directory)
        val store = AttachmentDraftStore(operations.directory)
        val sent = fileItem("sent")
        store.write(key, listOf(sent))
        val target = record(directory, key)
        val valid = target.readBytes()
        val failure = FileSystemException("record", null, "injected acceptance IO failure")
        val events = AtomicInteger()
        val collector = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            store.accepted.collect { events.incrementAndGet() }
        }
        try {
            operations.openInput = { path -> if (path == target.toPath()) throw failure else null }
            try {
                assertThrows(FileSystemException::class.java) {
                    runBlocking { store.removeAccepted(key, setOf(sent.id)) }
                }
            } finally {
                operations.reset()
            }
            operations.beforeDelete = { path -> if (path == target.toPath()) throw failure }
            try {
                assertThrows(FileSystemException::class.java) {
                    runBlocking { store.removeAccepted(key, setOf(sent.id)) }
                }
            } finally {
                operations.reset()
            }
            assertEquals(0, events.get())
            assertArrayEquals(valid, target.readBytes())
            store.write(key, listOf(sent))
            assertEquals(listOf(sent), store.read(key))
        } finally {
            collector.cancelAndJoin()
        }
    }

    @Test
    fun duplicateAndInvalidCanonicalUuidsAreRejectedBeforeReplacingTheRecord() = runBlocking {
        val directory = temporary.newFolder("drafts")
        val store = AttachmentDraftStore(directory)
        val previous = listOf(fileItem("previous"))
        store.write(key, previous)
        val target = record(directory, key)
        val valid = target.readBytes()
        val invalidIds = listOf("", "missing", "1-1-1-1-1", "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA", "z".repeat(36))
        invalidIds.forEach { id ->
            assertThrows(IllegalArgumentException::class.java) { runBlocking { store.write(key, listOf(fileItem(id = id))) } }
            assertThrows(IllegalArgumentException::class.java) { runBlocking { store.removeAccepted(key, setOf(id)) } }
        }
        val duplicate = fileItem("duplicate")
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { store.write(key, listOf(duplicate, duplicate.copy(attachment = fileItem("other").attachment))) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { store.removeAccepted(key, (0 until 9).map { itemId("accepted-$it") }.toSet()) }
        }

        assertArrayEquals(valid, target.readBytes())
        assertEquals(previous, store.read(key))
    }

    @Test
    fun missingDuplicateAndInvalidPersistedUuidsAreCorruptRatherThanRegenerated() = runBlocking {
        val saved = savedRecord()
        val item = saved.getValue("items").jsonArray.single().jsonObject
        val missing = JsonObject(item - "id")
        assertUnreadableRecordCannotBeOverwritten(
            JsonObject(saved + ("items" to JsonArray(listOf(missing)))).toString(), SerializationException::class.java
        )
        val invalid = JsonObject(item + ("id" to JsonPrimitive("invalid-uuid")))
        assertUnreadableRecordCannotBeOverwritten(
            JsonObject(saved + ("items" to JsonArray(listOf(invalid)))).toString(), IllegalArgumentException::class.java
        )
        assertUnreadableRecordCannotBeOverwritten(
            JsonObject(saved + ("items" to JsonArray(listOf(item, item)))).toString(), IllegalArgumentException::class.java
        )
        Unit
    }

    private suspend fun assertAllOperationsRejectUnsafeBoundary(store: AttachmentDraftStore) {
        assertThrows(IOException::class.java) { runBlocking { store.read(key) } }
        assertThrows(IOException::class.java) { runBlocking { store.write(key, listOf(fileItem())) } }
        assertThrows(IOException::class.java) { runBlocking { store.write(key, emptyList()) } }
        assertThrows(IOException::class.java) { runBlocking { store.removeSession(key.sessionId) } }
        assertThrows(IOException::class.java) { runBlocking { store.removeAccepted(key, setOf(itemId("accepted"))) } }
    }

    private suspend fun <T : Throwable> assertUnreadableRecordCannotBeOverwritten(
        serialized: String,
        type: Class<T>
    ): T {
        val directory = temporary.newFolder()
        val store = AttachmentDraftStore(directory)
        store.write(key, listOf(fileItem("previous")))
        val target = record(directory, key)
        target.writeText(serialized)
        val saved = target.readBytes()

        val failure = assertThrows(type) { runBlocking { store.read(key) } }
        assertThrows(type) { runBlocking { store.write(key, listOf(fileItem("replacement"))) } }
        assertThrows(type) { runBlocking { store.removeAccepted(key, setOf(itemId("accepted"))) } }

        assertArrayEquals(saved, target.readBytes())
        assertEquals(1, session(directory, key).listFiles()!!.size)
        return failure
    }

    private suspend fun savedRecord(item: AttachmentDraftItem = fileItem()): JsonObject {
        val directory = temporary.newFolder()
        AttachmentDraftStore(directory).write(key, listOf(item))
        return Json.parseToJsonElement(record(directory, key).readText()).jsonObject
    }

    private fun record(directory: File, draftKey: AttachmentDraftKey): File {
        val serialized = Json { encodeDefaults = true }.encodeToString(AttachmentDraftKey.serializer(), draftKey)
        return File(session(directory, draftKey), "${sha256(serialized)}.json")
    }

    private fun session(directory: File, draftKey: AttachmentDraftKey): File = File(directory, sha256(draftKey.sessionId))

    private fun ownedTemporary(directory: File, draftKey: AttachmentDraftKey): File =
        File(session(directory, draftKey), "${record(directory, draftKey).nameWithoutExtension}.${UUID.randomUUID()}.tmp")

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun itemId(value: String): String = UUID.nameUUIDFromBytes(value.toByteArray(Charsets.UTF_8)).toString()

    private fun fileItem(name: String = "report", id: String = itemId("file:$name")): AttachmentDraftItem = AttachmentDraftItem(
        attachment = AgentAttachment(
            fileName = "$name.pdf",
            containerPath = "/workspace/.aicode/attachments/$name.pdf",
            localPath = "/inert/metadata/$name.pdf",
            mimeType = "application/pdf",
            sizeBytes = 123456789,
            isImage = false
        ),
        id = id
    )

    private fun imageItem(bytes: ByteArray = imageBytes()): AttachmentDraftItem = AttachmentDraftItem(
        attachment = AgentAttachment(
            fileName = "image.png",
            containerPath = "/workspace/.aicode/attachments/image.png",
            localPath = "/inert/metadata/image.png",
            mimeType = "image/png",
            sizeBytes = bytes.size.toLong(),
            isImage = true
        ),
        image = AgentImage("image/png", Base64.getEncoder().encodeToString(bytes), "/workspace/.aicode/attachments/image.png"),
        id = itemId("image")
    )

    private class DraftFileOperations(folder: File) : FileSystemProvider() {
        private val original = folder.toPath().fileSystem
        private val delegate = original.provider()
        private val fileSystem = object : FileSystem() {
            override fun provider(): FileSystemProvider = this@DraftFileOperations
            override fun close() = Unit
            override fun isOpen(): Boolean = original.isOpen
            override fun isReadOnly(): Boolean = original.isReadOnly
            override fun getSeparator(): String = original.separator
            override fun getRootDirectories(): Iterable<Path> = original.rootDirectories.map(::wrap)
            override fun getFileStores() = original.fileStores
            override fun supportedFileAttributeViews(): Set<String> = original.supportedFileAttributeViews()
            override fun getPath(first: String, vararg more: String): Path = wrap(original.getPath(first, *more))
            override fun getPathMatcher(syntaxAndPattern: String): PathMatcher {
                val matcher = original.getPathMatcher(syntaxAndPattern)
                return PathMatcher { matcher.matches(unwrap(it)) }
            }
            override fun getUserPrincipalLookupService(): UserPrincipalLookupService = original.userPrincipalLookupService
            override fun newWatchService(): WatchService = original.newWatchService()
        }
        val directory: File = object : File(folder.path) {
            override fun toPath(): Path = wrap(super.toPath())
        }
        var beforeMove: ((Path, Path, Array<out CopyOption>) -> Unit)? = null
        var afterMove: ((Path, Path, Array<out CopyOption>) -> Unit)? = null
        var beforeDelete: ((Path) -> Unit)? = null
        var openInput: ((Path) -> InputStream?)? = null

        fun reset() {
            beforeMove = null
            afterMove = null
            beforeDelete = null
            openInput = null
        }

        override fun getScheme(): String = delegate.scheme
        override fun newFileSystem(uri: URI, env: MutableMap<String, *>): FileSystem =
            throw UnsupportedOperationException("The fixture only wraps its existing temporary filesystem")
        override fun getFileSystem(uri: URI): FileSystem = fileSystem
        override fun getPath(uri: URI): Path = wrap(delegate.getPath(uri))
        override fun newInputStream(path: Path, vararg options: OpenOption): InputStream =
            openInput?.invoke(unwrap(path)) ?: delegate.newInputStream(unwrap(path), *options)
        override fun newFileChannel(path: Path, options: MutableSet<out OpenOption>, vararg attrs: FileAttribute<*>): FileChannel =
            delegate.newFileChannel(unwrap(path), options, *attrs)
        override fun newByteChannel(path: Path, options: MutableSet<out OpenOption>, vararg attrs: FileAttribute<*>): SeekableByteChannel =
            delegate.newByteChannel(unwrap(path), options, *attrs)
        override fun newDirectoryStream(dir: Path, filter: DirectoryStream.Filter<in Path>): DirectoryStream<Path> {
            val stream = delegate.newDirectoryStream(unwrap(dir)) { filter.accept(wrap(it)) }
            return object : DirectoryStream<Path> {
                override fun close() = stream.close()
                override fun iterator(): MutableIterator<Path> = wrapIterator(stream.iterator())
            }
        }
        override fun createDirectory(dir: Path, vararg attrs: FileAttribute<*>) = delegate.createDirectory(unwrap(dir), *attrs)
        override fun delete(path: Path) {
            beforeDelete?.invoke(unwrap(path))
            delegate.delete(unwrap(path))
        }
        override fun copy(source: Path, target: Path, vararg options: CopyOption) =
            delegate.copy(unwrap(source), unwrap(target), *options)
        override fun move(source: Path, target: Path, vararg options: CopyOption) {
            val from = unwrap(source)
            val to = unwrap(target)
            beforeMove?.invoke(from, to, options)
            delegate.move(from, to, *options)
            afterMove?.invoke(from, to, options)
        }
        override fun isSameFile(path: Path, path2: Path): Boolean = delegate.isSameFile(unwrap(path), unwrap(path2))
        override fun isHidden(path: Path): Boolean = delegate.isHidden(unwrap(path))
        override fun getFileStore(path: Path) = delegate.getFileStore(unwrap(path))
        override fun checkAccess(path: Path, vararg modes: AccessMode) = delegate.checkAccess(unwrap(path), *modes)
        override fun <V : FileAttributeView> getFileAttributeView(path: Path, type: Class<V>, vararg options: LinkOption): V? =
            delegate.getFileAttributeView(unwrap(path), type, *options)
        override fun <A : BasicFileAttributes> readAttributes(path: Path, type: Class<A>, vararg options: LinkOption): A =
            delegate.readAttributes(unwrap(path), type, *options)
        override fun readAttributes(path: Path, attributes: String, vararg options: LinkOption): MutableMap<String, Any> =
            delegate.readAttributes(unwrap(path), attributes, *options)
        override fun setAttribute(path: Path, attribute: String, value: Any, vararg options: LinkOption) =
            delegate.setAttribute(unwrap(path), attribute, value, *options)

        private fun wrap(path: Path): Path = FixturePath(path)
        private fun wrapIterator(iterator: MutableIterator<Path>): MutableIterator<Path> = object : MutableIterator<Path> {
            override fun hasNext(): Boolean = iterator.hasNext()
            override fun next(): Path = wrap(iterator.next())
            override fun remove() = iterator.remove()
        }
        private fun unwrap(path: Path): Path {
            if (path is FixturePath) {
                require(path.owner === this) { "The path belongs to another draft fixture" }
                return path.delegate
            }
            require(path.fileSystem === original) { "The path belongs to another filesystem" }
            return path
        }

        private inner class FixturePath(val delegate: Path) : Path by delegate {
            val owner = this@DraftFileOperations
            override fun getFileSystem(): FileSystem = this@DraftFileOperations.fileSystem
            override fun getRoot(): Path? = delegate.root?.let(::wrap)
            override fun getParent(): Path? = delegate.parent?.let(::wrap)
            override fun getFileName(): Path? = delegate.fileName?.let(::wrap)
            override fun getName(index: Int): Path = wrap(delegate.getName(index))
            override fun subpath(beginIndex: Int, endIndex: Int): Path = wrap(delegate.subpath(beginIndex, endIndex))
            override fun normalize(): Path = wrap(delegate.normalize())
            override fun toAbsolutePath(): Path = wrap(delegate.toAbsolutePath())
            override fun toRealPath(vararg options: LinkOption): Path = wrap(delegate.toRealPath(*options))
            override fun resolve(other: Path): Path = wrap(delegate.resolve(unwrap(other)))
            override fun resolve(other: String): Path = wrap(delegate.resolve(other))
            override fun resolveSibling(other: Path): Path = wrap(delegate.resolveSibling(unwrap(other)))
            override fun resolveSibling(other: String): Path = wrap(delegate.resolveSibling(other))
            override fun relativize(other: Path): Path = wrap(delegate.relativize(unwrap(other)))
            override fun startsWith(other: Path): Boolean = delegate.startsWith(unwrap(other))
            override fun endsWith(other: Path): Boolean = delegate.endsWith(unwrap(other))
            override fun compareTo(other: Path): Int = delegate.compareTo(unwrap(other))
            override fun iterator(): MutableIterator<Path> = wrapIterator(delegate.iterator())
            override fun equals(other: Any?): Boolean =
                other is FixturePath && other.owner === owner && other.delegate == delegate
            override fun hashCode(): Int = 31 * System.identityHashCode(owner) + delegate.hashCode()
            override fun toString(): String = delegate.toString()
        }
    }

    private fun imageBytes(): ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/l84AAAAASUVORK5CYII="
    )
}
