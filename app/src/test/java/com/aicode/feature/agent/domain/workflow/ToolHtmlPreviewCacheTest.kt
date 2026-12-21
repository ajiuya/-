package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.filepreview.domain.PreviewLimits
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ToolHtmlPreviewCacheTest {
    @get:Rule val temporary = TemporaryFolder()
    private val cache get() = File(temporary.root, "cache").apply { mkdir() }
    private val files get() = File(cache, ToolHtmlPreviewCache.DIRECTORY)
    private val original get() = File(temporary.root, "source.copy")
    private val html = "<svg><text>sent</text></svg>"
    private val item get() = AgentAttachment("renamed.txt", "~/workspace/site/page.HTML", original.absolutePath,
        "text/plain", html.length.toLong(), false)

    private suspend fun publish(items: List<AgentAttachment>): List<AgentAttachment> =
        ToolHtmlPreviewCache.stage(cache, "s", "tool_send", items)?.use { it.publish() } ?: items

    private suspend fun store(): AgentAttachment {
        original.writeText(html)
        return publish(listOf(item)).single()
    }

    private fun open(file: AgentAttachment) = ToolHtmlPreviewCache.open(cache, "s", "tool_send", 0, file)

    @Test fun onlyRealHtmlSuffixesAndBoundedNonImageFilesQualify() {
        for (ext in listOf("htm", "HTML", "xHt", "xhtml")) {
            assertTrue(ToolHtmlPreviewCache.eligible(item.copy(containerPath = "~/workspace/doc.$ext")))
        }
        for (path in listOf("file", "page.html.txt", "index.htm?x", "page.html#x", "dir.html/p", "", "x.svg", "x.png", "x.apk", "x.mp4")) {
            assertFalse(path, ToolHtmlPreviewCache.eligible(item.copy(containerPath = path, fileName = "page.html", mimeType = "text/html")))
        }
        assertFalse(ToolHtmlPreviewCache.eligible(item.copy(isImage = true)))
        assertFalse(ToolHtmlPreviewCache.eligible(item.copy(sizeBytes = 0)))
        assertFalse(ToolHtmlPreviewCache.eligible(item.copy(sizeBytes = PreviewLimits.TEXT_BYTES + 1L)))
    }

    @Test fun percentInAnAttachmentPathIsPartOfTheSentName() = runBlocking {
        original.writeText(html)
        for (name in listOf("完成100%.html", "report%20v2.html")) {
            val path = "~/workspace/site/$name"
            val file = publish(listOf(item.copy(containerPath = path))).single()
            requireNotNull(open(file)).use { source ->
                assertEquals(path, source.entryPath)
                assertEquals(name, source.cachedHtmlName)
                assertEquals(html, source.openRead().bufferedReader().use { it.readText() })
            }
        }
    }

    @Test fun mixedAttachmentsPreserveOrderAndMetadataAndOpenOnlyTheirOwnSnapshot() = runBlocking {
        original.writeText(html)
        val items = listOf(item, item.copy(containerPath = "other.txt"), item.copy(containerPath = "last.XHTML"))
        val result = publish(items)
        assertEquals(items, result.map { it.copy(inlineHtmlId = null) })
        assertNull(result[1].inlineHtmlId)
        assertNotEquals(result[0].inlineHtmlId, result[2].inlineHtmlId)
        assertEquals(result, Json.decodeFromString<List<AgentAttachment>>(Json.encodeToString(result)))
        assertNull(Json.decodeFromString<AgentAttachment>(Json.encodeToString(item)).inlineHtmlId)
        original.writeText("changed original")
        for (index in listOf(0, 2)) {
            requireNotNull(ToolHtmlPreviewCache.open(cache, "s", "tool_send", index, result[index])).use { source ->
                assertFalse(source.relatedFilesAvailable)
                assertEquals(html, source.openRead().bufferedReader().use { it.readText() })
                assertThrows(IOException::class.java) { source.resolve("sibling.css") }
            }
        }
        assertEquals("changed original", original.readText())
    }

    @Test fun cancelledBatchNeverEvictsOrLeavesUnpublishedFilesInAFullCache() = runBlocking {
        val old = store()
        repeat(255) { File(files, "%064x.copy".format(it)).writeText("old") }
        val before = files.list()!!.toSet()
        assertEquals(256, before.size)
        val job = launch {
            val batch = requireNotNull(ToolHtmlPreviewCache.stage(cache, "s", "tool_send",
                listOf(item, item.copy(containerPath = "next.html"))))
            batch.use {
                assertEquals(2, files.listFiles()!!.count { it.extension == "tmp" })
                cancel()
                it.publish()
                fail("Cancelled batch was published")
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(before, files.list()!!.toSet())
        requireNotNull(open(old)).use { assertEquals(html, it.openRead().bufferedReader().readText()) }
    }

    @Test fun cancellationBetweenAtomicMovesRemovesOnlyNewCopies() = runBlocking {
        val old = store()
        val previous = File(files, "${old.inlineHtmlId}.copy")
        val next = item.copy(inlineHtmlId = "1".repeat(64))
        val added = File(files, "${next.inlineHtmlId}.copy")
        val staged = listOf(old, next).associate { card ->
            requireNotNull(card.inlineHtmlId) to File.createTempFile(".html-", ".tmp", files).apply { writeText(html) }
        }
        val cards = object : AbstractList<AgentAttachment>() {
            override val size = 3
            override fun get(index: Int): AgentAttachment = when (index) {
                0 -> old
                1 -> next
                else -> {
                    assertTrue(previous.exists() && added.exists())
                    throw CancellationException("interrupted")
                }
            }
        }
        try {
            ToolHtmlPreviewCache.Batch(files, cards, staged).use { it.publish() }
            fail("Cancellation not propagated")
        } catch (e: CancellationException) {
            assertEquals("interrupted", e.message)
        }
        assertEquals(listOf(previous), files.listFiles()!!.toList())
        requireNotNull(open(old)).close()
    }

    @Test fun metadataOverBudgetDoesNotEvictValidCachedFiles() = runBlocking {
        val old = store()
        repeat(255) { File(files, "%064x.copy".format(it)).writeText("old") }
        val before = files.list()!!.toSet()
        val large = item.copy(fileName = "x".repeat(20_000))
        assertNull(ToolHtmlPreviewCache.stage(cache, "s", "other", listOf(large)))
        assertEquals(before, files.list()!!.toSet())
        requireNotNull(open(old)).close()
    }

    @Test fun historyCannotRebindAnotherSessionCallPathOrPosition() = runBlocking {
        val file = store()
        assertTrue(requireNotNull(file.inlineHtmlId).matches(Regex("[a-f0-9]{64}")))
        assertNull(ToolHtmlPreviewCache.open(cache, "other", "tool_send", 0, file))
        assertNull(ToolHtmlPreviewCache.open(cache, "s", "tool_other", 0, file))
        assertNull(ToolHtmlPreviewCache.open(cache, "s", "tool_send", 1, file))
        assertNull(open(file.copy(containerPath = "other.html")))
        assertNull(open(file.copy(inlineHtmlId = "../source")))
        assertNull(open(file.copy(inlineHtmlId = null)))
        assertNull(open(file.copy(sizeBytes = file.sizeBytes + 1)))
    }

    @Test fun replacedOrMissingCopyNeverRereadsOriginalOrChangesOpenedBytes() = runBlocking {
        val file = store()
        val copy = File(files, "${file.inlineHtmlId}.copy")
        requireNotNull(open(file)).use { source ->
            copy.writeText(html.replace("sent", "edit"))
            assertEquals(html, source.openRead().bufferedReader().use { it.readText() })
            assertNull(open(file))
        }
        assertTrue(copy.delete())
        assertNull(open(file))
        Files.createSymbolicLink(copy.toPath(), original.toPath())
        assertNull(open(file))
        assertEquals(html, original.readText())
    }

    @Test fun deletingAnOpenSnapshotInvalidatesOnlyThatPreview() = runBlocking {
        val file = store()
        requireNotNull(open(file)).use { source ->
            assertTrue(File(files, "${file.inlineHtmlId}.copy").delete())
            assertThrows(IOException::class.java) { source.checkCurrent() }
            assertFalse(source.valid.value)
        }
        assertEquals(html, original.readText())
    }

    @Test fun exactLimitAcceptedAndLengthMismatchOrLinkedCacheLeavesCardUnchanged() = runBlocking {
        original.writeBytes(ByteArray(PreviewLimits.TEXT_BYTES))
        val limit = item.copy(sizeBytes = original.length())
        assertEquals(item, publish(listOf(item)).single())
        val stored = publish(listOf(limit)).single()
        requireNotNull(open(stored)).use { assertEquals(limit.sizeBytes, it.size) }
        original.appendText("x")
        assertEquals(limit, publish(listOf(limit)).single())
        val moved = File(temporary.root, "moved")
        assertTrue(files.renameTo(moved))
        Files.createSymbolicLink(files.toPath(), moved.toPath())
        assertNull(open(stored))
        original.writeText(html)
        assertEquals(item, publish(listOf(item)).single())
        assertEquals(html, original.readText())
    }
}
