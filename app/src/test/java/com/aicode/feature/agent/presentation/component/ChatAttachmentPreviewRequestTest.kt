package com.aicode.feature.agent.presentation.component

import com.aicode.core.util.ImageDownscaler
import com.aicode.feature.agent.presentation.AgentAttachment
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChatAttachmentPreviewRequestTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun validCacheFileIsUsedAsAStandalonePreviewSnapshot() {
        val cache = temporary.newFolder("cache")
        val file = File(cache, "artifact.apk").apply { writeText("apk") }

        val request = attachmentPreviewRequest(attachment(file.absolutePath), cache)

        assertEquals("~/workspace/artifact.apk", request.path)
        assertEquals(file.canonicalPath, request.cachedPath)
        assertEquals("artifact.apk", request.title)
    }

    @Test
    fun htmlCardKeepsTheLiteralPathWithAndWithoutItsLocalCopy() {
        val cache = temporary.newFolder("cache")
        val file = File(cache, "page.copy").apply { writeText("<p/>") }
        val path = "~/workspace/100%/report%20v2.html"
        val card = attachment(file.absolutePath).copy(fileName = "Report", containerPath = path, mimeType = "text/plain")
        val cached = attachmentPreviewRequest(card, cache)
        assertEquals(path, cached.path)
        assertTrue(cached.literalPath)
        assertEquals(file.canonicalPath, cached.cachedPath)
        assertTrue(file.delete())
        assertEquals(cached.copy(cachedPath = ""), attachmentPreviewRequest(card, cache))
    }

    @Test
    fun missingCacheFileFallsBackToTheCurrentWorkspacePath() {
        val cache = temporary.newFolder("cache")

        val request = attachment(File(cache, "expired.apk").absolutePath).let { attachmentPreviewRequest(it, cache) }

        assertEquals("~/workspace/artifact.apk", request.path)
        assertTrue(request.cachedPath.isEmpty())
    }

    @Test
    fun fileOutsideCacheCannotBecomeAnAuthorizedPreviewSnapshot() {
        val cache = temporary.newFolder("cache")
        val outside = File(temporary.root, "outside.apk").apply { writeText("apk") }

        val request = attachmentPreviewRequest(attachment(outside.absolutePath), cache)

        assertEquals("~/workspace/artifact.apk", request.path)
        assertTrue(request.cachedPath.isEmpty())
    }

    @Test
    fun reselectUsesTheFileEntryAndItsOutputMimeWithoutChangingOriginalMetadata() {
        val file = temporary.newFile("source.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val attachment = imageAttachment(file, "image/png")
        mockkObject(ImageDownscaler)
        try {
            every { ImageDownscaler.downscaleFileToBase64(file, "image/png", IMAGE_LIMIT, IMAGE_LIMIT, any()) } returns
                ("image/jpeg" to "model-copy")

            val pending = attachment.toPendingAttachment()

            assertEquals(attachment.fileName, pending.fileName)
            assertEquals(attachment.containerPath, pending.containerPath)
            assertEquals(attachment.localPath, pending.localPath)
            assertEquals("image/png", pending.mimeType)
            assertEquals(attachment.sizeBytes, pending.sizeBytes)
            assertEquals("image/jpeg", pending.image?.mimeType)
            assertEquals("model-copy", pending.image?.base64Data)
            assertEquals(attachment.containerPath, pending.image?.path)
            verify(exactly = 1) { ImageDownscaler.downscaleFileToBase64(any<File>(), any(), IMAGE_LIMIT, IMAGE_LIMIT, any()) }
            verify(exactly = 0) { ImageDownscaler.downscaleToBase64(any<ByteArray>(), any()) }
            assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
        } finally {
            unmockkObject(ImageDownscaler)
        }
    }

    @Test
    fun reselectKeepsItsHistoricalBudgetInsteadOfApplyingTheUploadFiveMiBGate() {
        val file = temporary.newFile("existing.gif")
        val size = 5L * 1024 * 1024 + 1
        RandomAccessFile(file, "rw").use { it.setLength(size) }

        val pending = imageAttachment(file, "image/gif").toPendingAttachment()

        assertEquals("image/gif", pending.image?.mimeType)
        assertEquals(size, Base64.getDecoder().decode(requireNotNull(pending.image).base64Data).size.toLong())
        assertEquals(size, file.length())
    }

    @Test
    fun oversizedHistoryImageKeepsAttachmentMetadataAndOriginalFileWithoutBase64() {
        val file = temporary.newFile("oversized.gif")
        RandomAccessFile(file, "rw").use { it.setLength(IMAGE_LIMIT + 1) }
        val original = imageAttachment(file, "image/gif")

        val pending = original.toPendingAttachment()

        assertNull(pending.image)
        assertEquals(original.fileName, pending.fileName)
        assertEquals(original.containerPath, pending.containerPath)
        assertEquals(original.localPath, pending.localPath)
        assertEquals(original.mimeType, pending.mimeType)
        assertEquals(original.sizeBytes, pending.sizeBytes)
        assertEquals(IMAGE_LIMIT + 1, file.length())
    }

    @Test
    fun reselectCancellationPropagatesWithoutTurningIntoAnOrdinaryAttachment() {
        val file = temporary.newFile("cancelled.png").apply { writeBytes(byteArrayOf(1)) }
        val cancelled = CancellationException("reselect owner cancelled")
        mockkObject(ImageDownscaler)
        try {
            every { ImageDownscaler.downscaleFileToBase64(any<File>(), any(), IMAGE_LIMIT, IMAGE_LIMIT, any()) } throws cancelled

            val failure = assertThrows(CancellationException::class.java) {
                imageAttachment(file, "image/png").toPendingAttachment()
            }

            assertSame(cancelled, failure)
            assertTrue(file.isFile)
        } finally {
            unmockkObject(ImageDownscaler)
        }
    }

    private fun imageAttachment(file: File, mime: String) = AgentAttachment(
        file.name, "~/workspace/${file.name}", file.path, mime, file.length(), true
    )

    private fun attachment(localPath: String) = AgentAttachment(
        fileName = "artifact.apk",
        containerPath = "~/workspace/artifact.apk",
        localPath = localPath,
        mimeType = "application/vnd.android.package-archive",
        sizeBytes = 3,
        isImage = false,
    )

    private companion object {
        const val IMAGE_LIMIT = 40L * 1024 * 1024
    }
}
