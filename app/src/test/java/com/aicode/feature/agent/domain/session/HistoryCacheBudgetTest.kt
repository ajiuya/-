package com.aicode.feature.agent.domain.session

import androidx.room.InvalidationTracker
import com.aicode.core.util.ImageDownscaler
import com.aicode.feature.agent.data.local.dao.AgentMessageDao
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.presentation.AgentAttachment
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.File
import java.io.RandomAccessFile
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HistoryCacheBudgetTest {
    @get:Rule val temporary = TemporaryFolder()
    private val dao = mockk<AgentMessageDao>(relaxed = true)
    private val database = mockk<AgentDatabase> {
        every { invalidationTracker } returns mockk<InvalidationTracker>(relaxed = true)
    }
    private val persistence = MessagePersistenceUseCase(dao, database)

    @Test
    fun switchingSessionsKeepsOnlyEightCachedHistoriesWithoutChangingTheirText() = runTest {
        coEvery { dao.getMessagesBySessionOnce(any()) } answers {
            val session = firstArg<String>()
            listOf(row(session, "Complete text for $session"))
        }
        val first = persistence.buildHistory("session-0", "[pending]")
        assertSame(first, persistence.buildHistory("session-0", "[pending]"))
        repeat(8) { persistence.buildHistory("session-${it + 1}", "[pending]") }
        assertEquals(8, persistence.cachedHistoryEntries)
        assertTrue(persistence.cachedHistoryBytes in 1..(32L * 1024 * 1024))
        assertEquals(first, persistence.buildHistory("session-0", "[pending]"))
        coVerify(exactly = 2) { dao.getMessagesBySessionOnce("session-0") }
    }

    @Test
    fun oversizeHistoryIsReturnedWholeButNotKeptInTheCache() = runTest {
        val content = "x".repeat(17 * 1024 * 1024)
        coEvery { dao.getMessagesBySessionOnce("large") } returns listOf(row("large", content))
        val result = persistence.buildHistory("large", "[pending]")
        assertEquals(content, (result.single() as AgentMessage.UserMessage).content)
        assertEquals(0, persistence.cachedHistoryEntries)
        assertEquals(0L, persistence.cachedHistoryBytes)
    }

    @Test
    fun releasingSessionPreventsAnInFlightBuilderFromPublishingOldContent() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { dao.getMessagesBySessionOnce("session") } coAnswers {
            entered.complete(Unit)
            release.await()
            listOf(row("session", "Obsolete content"))
        } andThen listOf(row("session", "Current content"))
        val build = async { persistence.buildHistory("session", "[pending]") }
        entered.await()
        persistence.releaseSessionCache("session")
        release.complete(Unit)
        val result = build.await()
        assertEquals("Current content", (result.single() as AgentMessage.UserMessage).content)
        coVerify(exactly = 2) { dao.getMessagesBySessionOnce("session") }
    }

    @Test
    fun imageEntryEvictionAndReleaseKeepTheByteLedgerExact() = runTest {
        mockkObject(ImageDownscaler)
        try {
            every { ImageDownscaler.downscaleFileToBase64(any<File>(), any(), 40L * 1024 * 1024, 40L * 1024 * 1024, any()) } returns ("image/png" to "encoded")
            val files = (0..12).map { index -> temporary.newFile("image-$index.png").apply { writeBytes(byteArrayOf(index.toByte())) } }
            coEvery { dao.getMessagesBySessionOnce(any()) } answers {
                val index = firstArg<String>().substringAfter("session-").toInt()
                val file = files[index]
                val attachment = AgentAttachment(file.name, "~/workspace/${file.name}", file.path, "image/png", file.length(), true)
                listOf(row("session-$index", "Image $index").copy(attachmentsJson = Json.encodeToString(listOf(attachment))))
            }
            files.indices.forEach { persistence.buildHistory("session-$it", "[pending]") }
            val expected = files.drop(1).sumOf { file ->
                val key = "${file.path}:${file.length()}:${file.lastModified()}"
                128L + (key.length.toLong() + "image/png".length + "encoded".length) * 2
            }
            assertEquals(12, persistence.cachedImageEntries)
            assertEquals(expected, persistence.cachedImageBytes)
            verify(exactly = 13) { ImageDownscaler.downscaleFileToBase64(any<File>(), any(), 40L * 1024 * 1024, 40L * 1024 * 1024, any()) }
            persistence.buildHistory("session-0", "[pending]")
            verify(exactly = 14) { ImageDownscaler.downscaleFileToBase64(any<File>(), any(), 40L * 1024 * 1024, 40L * 1024 * 1024, any()) }
            assertEquals(12, persistence.cachedImageEntries)
            persistence.releaseSessionCache("session-0")
            assertEquals(0, persistence.cachedImageEntries)
            assertEquals(0L, persistence.cachedImageBytes)
            assertFalse(files.any { !it.exists() })
        } finally {
            unmockkObject(ImageDownscaler)
        }
    }

    @Test
    fun historicalGifAboveTheUploadBudgetStillLoadsWithinItsOwnBoundedBudget() = runTest {
        val file = temporary.newFile("existing.gif")
        val size = 5L * 1024 * 1024 + 1
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        val attachment = AgentAttachment(file.name, "~/workspace/${file.name}", file.path, "image/gif", size, true)
        coEvery { dao.getMessagesBySessionOnce("session") } returns listOf(
            row("session", "Retain historical image").copy(attachmentsJson = Json.encodeToString(listOf(attachment)))
        )

        val user = persistence.buildHistory("session", "[pending]").single() as AgentMessage.UserMessage

        assertEquals("image/gif", user.images.single().mimeType)
        assertEquals(size, Base64.getDecoder().decode(user.images.single().base64Data).size.toLong())
        assertTrue(user.content.contains(attachment.containerPath))
        assertEquals(1, persistence.cachedImageEntries)
        assertEquals(size, file.length())
    }

    @Test
    fun historyBeyondFortyMiBKeepsAttachmentTextAndFileWithoutFillingTheImageCache() = runTest {
        val file = temporary.newFile("oversized.gif")
        val size = 40L * 1024 * 1024 + 1
        RandomAccessFile(file, "rw").use { it.setLength(size) }
        val attachment = AgentAttachment(file.name, "~/workspace/${file.name}", file.path, "image/gif", size, true)
        coEvery { dao.getMessagesBySessionOnce("session") } returns listOf(
            row("session", "Retain attachment reference").copy(attachmentsJson = Json.encodeToString(listOf(attachment)))
        )

        val history = persistence.buildHistory("session", "[pending]")
        val user = history.single() as AgentMessage.UserMessage

        assertTrue(user.images.isEmpty())
        assertTrue(user.content.startsWith("Retain attachment reference"))
        assertTrue(user.content.contains(attachment.fileName))
        assertTrue(user.content.contains(attachment.containerPath))
        assertEquals(0, persistence.cachedImageEntries)
        assertEquals(0L, persistence.cachedImageBytes)
        assertSame(history, persistence.buildHistory("session", "[pending]"))
        assertEquals(size, file.length())
    }

    private fun row(session: String, content: String) =
        AgentMessageEntity("user-$session", session, "USER", content, 1)
}
