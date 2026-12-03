package com.aicode.feature.agent.domain.tool.file

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.util.Base64
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.gemini.GeminiApi
import com.aicode.feature.agent.data.remote.openai.OpenAIApi
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.data.repository.ProviderKeyRotator
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import io.mockk.Called
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE, application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ViewImageToolTest {
    @get:Rule val temporary = TemporaryFolder()

    private val fileAccess = mockk<FileAccessProvider>()
    private val visionSessionStore = mockk<VisionSessionStore>()
    private val providers = mockk<AIProviderRepository>()
    private val defaults = mockk<DefaultModelSettingsRepository>()
    private val metadata = mockk<ModelMetadataService>()
    private val records = mockk<LlmCallRecordDao>()
    private val openAIApi = mockk<OpenAIApi>()
    private val anthropicApi = mockk<AnthropicApi>()
    private val geminiApi = mockk<GeminiApi>()
    private val path = "~/workspace/remote-photo.png"
    private val provider = AIProviderConfig(
        id = "provider", name = "Vision provider", type = ProviderType.OPENAI,
        apiKey = "test-only", baseUrl = "", defaultModel = "vision-model"
    )
    private lateinit var tool: ViewImageTool

    @Before
    fun prepare() {
        mockkObject(FileLogger)
        every { FileLogger.d(any(), any()) } returns Unit
        every { FileLogger.e(any(), any(), any()) } returns Unit
        every { fileAccess.toDisplayPath(any()) } answers { firstArg() }
        coEvery { providers.getProviderById(provider.id) } returns provider
        coEvery { defaults.getDefaultProviderId() } returns provider.id
        coEvery { defaults.getDefaultModel() } returns provider.defaultModel
        coEvery { metadata.resolve(provider.id, provider.type, provider.defaultModel) } returns
            ModelMetadata(id = provider.defaultModel, contextTokens = 4096, supportsVision = true)
        tool = ViewImageTool(
            fileAccess = fileAccess,
            visionSessionStore = visionSessionStore,
            aiProviderRepository = providers,
            defaultModelSettingsRepository = defaults,
            generalSettingsRepository = mockk(),
            visionModelSettingsRepository = mockk(),
            modelMetadataService = metadata,
            sessionUseCase = mockk(),
            llmCallRecordDao = records,
            openAIApi = openAIApi,
            anthropicApi = anthropicApi,
            geminiApi = geminiApi,
            keyRotator = ProviderKeyRotator(),
            requestConcurrencyLimiter = ProviderRequestConcurrencyLimiter(),
            appContext = RuntimeEnvironment.getApplication()
        )
    }

    @After
    fun release() {
        try {
            verify(exactly = 0) {
                fileAccess.exists(any())
                fileAccess.isFile(any())
                fileAccess.fileSize(any())
                fileAccess.readBytes(any())
                fileAccess.readBytes(any(), any())
            }
            verify {
                visionSessionStore wasNot Called
                records wasNot Called
                openAIApi wasNot Called
                anthropicApi wasNot Called
                geminiApi wasNot Called
            }
        } finally {
            unmockkObject(FileLogger)
        }
    }

    @Test
    fun pngAndJpegUseContentMimeForCopyMissingAndMisleadingSuffixes() = runTest {
        val samples = listOf(
            Triple("remote.png", Bitmap.CompressFormat.PNG, "image/png"),
            Triple("remote.copy", Bitmap.CompressFormat.PNG, "image/png"),
            Triple("remote", Bitmap.CompressFormat.PNG, "image/png"),
            Triple("png.jpg", Bitmap.CompressFormat.PNG, "image/png"),
            Triple("remote.jpg", Bitmap.CompressFormat.JPEG, "image/jpeg"),
            Triple("jpeg.copy", Bitmap.CompressFormat.JPEG, "image/jpeg"),
            Triple("jpeg", Bitmap.CompressFormat.JPEG, "image/jpeg"),
            Triple("jpeg.png", Bitmap.CompressFormat.JPEG, "image/jpeg")
        )
        for ((name, format, mime) in samples) {
            val copy = bitmapFile(name, format)
            every { fileAccess.copyToLocal(path) } returns copy
            val image = successImage(viewImage())
            assertEquals(name, mime, image.mimeType)
            assertEquals(path, image.path)
            assertArrayEquals(name, copy.readBytes(), imageBytes(image))
            assertTrue(copy.isFile)
        }
        verify(exactly = samples.size) { fileAccess.copyToLocal(path) }
    }

    @Test
    fun highAndOriginalRetainFullDimensionsAndBytesUpToFourMiB() = runTest {
        val copy = bitmapFile("large.copy", Bitmap.CompressFormat.PNG, 2048, 1024)
        setFileSize(copy, 4L * 1024 * 1024)
        val expected = copy.readBytes()
        every { fileAccess.copyToLocal(path) } returns copy
        for (detail in listOf("high", "original")) {
            val image = successImage(viewImage(detail))
            assertEquals("image/png", image.mimeType)
            assertArrayEquals(expected, imageBytes(image))
            assertDimensions(image, 2048, 1024)
        }
        assertArrayEquals(expected, copy.readBytes())
        verify(exactly = 2) { fileAccess.copyToLocal(path) }
    }

    @Test
    fun highAndOriginalConvertCopiesAboveFourMiBToBoundedJpeg() = runTest {
        val copy = bitmapFile("oversize.png", Bitmap.CompressFormat.PNG, 2048, 1024)
        setFileSize(copy, 4L * 1024 * 1024 + 1)
        every { fileAccess.copyToLocal(path) } returns copy
        for (detail in listOf("high", "original")) {
            val image = successImage(viewImage(detail))
            assertEquals("image/jpeg", image.mimeType)
            assertDimensions(image, 1536, 768)
            assertTrue(imageBytes(image).size <= 512 * 1024)
        }
        assertEquals(4L * 1024 * 1024 + 1, copy.length())
        verify(exactly = 2) { fileAccess.copyToLocal(path) }
    }

    @Test
    fun lowAlwaysEncodesAtMost512PixelsWithinItsCompressionBudget() = runTest {
        val copy = bitmapFile("low.copy", Bitmap.CompressFormat.PNG, 2048, 1024)
        every { fileAccess.copyToLocal(path) } returns copy
        val image = successImage(viewImage("low"))
        assertEquals("image/jpeg", image.mimeType)
        assertDimensions(image, 512, 256)
        assertTrue(imageBytes(image).size <= 96 * 1024)
        assertTrue(copy.isFile)
        verify(exactly = 1) { fileAccess.copyToLocal(path) }
    }

    @Test
    fun lowDoesNotUpscaleSmallCopies() = runTest {
        val copy = bitmapFile("small.jpg", Bitmap.CompressFormat.JPEG, 32, 16)
        every { fileAccess.copyToLocal(path) } returns copy
        val image = successImage(viewImage("low"))
        assertEquals("image/jpeg", image.mimeType)
        assertDimensions(image, 32, 16)
    }

    @Test
    fun nonImageWithImageSuffixIsRejectedWithoutDeletingTheFile() = runTest {
        val copy = temporary.newFile("fake.png").apply { writeText("not an image") }
        every { fileAccess.copyToLocal(path) } returns copy
        assertError("UNSUPPORTED_IMAGE", viewImage())
        assertEquals("not an image", copy.readText())
    }

    @Test
    fun emptyFileIsRejectedWithoutDeletingIt() = runTest {
        val copy = temporary.newFile("empty.copy")
        every { fileAccess.copyToLocal(path) } returns copy
        assertError("EMPTY_FILE", viewImage())
        assertTrue(copy.isFile)
    }

    @Test
    fun missingCopyAndDirectoryAreCheckedOnTheReturnedFile() = runTest {
        every { fileAccess.copyToLocal(path) } returns File(temporary.root, "missing.png")
        assertError("FILE_NOT_FOUND", viewImage())
        val directory = temporary.newFolder("directory.png")
        every { fileAccess.copyToLocal(path) } returns directory
        assertError("NOT_A_FILE", viewImage())
        assertTrue(directory.isDirectory)
    }

    @Test
    fun copyFailureKeepsTheReadImageErrorContract() = runTest {
        every { fileAccess.copyToLocal(path) } throws IOException("Download failed")
        val result = viewImage()
        assertError("READ_IMAGE_ERROR", result)
        assertEquals("Download failed", (result as ToolResult.Error).message)
    }

    @Test
    fun cancellationFromCopyIsRethrownUnchanged() = runTest {
        val cancelled = CancellationException("Copy cancelled")
        every { fileAccess.copyToLocal(path) } throws cancelled
        assertSame(cancelled, runCatching { viewImage() }.exceptionOrNull())
        verify(exactly = 1) { fileAccess.copyToLocal(path) }
    }

    @Test
    fun cancellationFromDisplayPathIsNotConvertedToAnImageError() = runTest {
        val copy = bitmapFile("cancelled.copy", Bitmap.CompressFormat.PNG)
        val cancelled = CancellationException("Source changed")
        every { fileAccess.copyToLocal(path) } returns copy
        every { fileAccess.toDisplayPath(path) } throws cancelled
        assertSame(cancelled, runCatching { viewImage() }.exceptionOrNull())
        assertTrue(copy.isFile)
    }

    @Test
    fun capturedSourceInvalidationAfterCopyRejectsTheImageAndKeepsTheCopy() = runTest {
        val copy = bitmapFile("stale.copy", Bitmap.CompressFormat.PNG)
        var current = true
        val execution = WorkspaceExecutionContext(
            ExecutionMode.REMOTE_SSH, "captured", fileAccess, null, null,
            checkSource = { if (!current) throw CancellationException("Source changed") }
        )
        every { fileAccess.copyToLocal(path) } answers { current = false; copy }
        val failure = runCatching { withContext(execution) { viewImage() } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(copy.isFile)
        verify(exactly = 0) { fileAccess.toDisplayPath(any()) }
    }

    @Test
    fun capturedSourceInvalidationBeforeReturningEncodedBytesIsRejected() = runTest {
        val copy = bitmapFile("late-change.copy", Bitmap.CompressFormat.PNG)
        var current = true
        val execution = WorkspaceExecutionContext(
            ExecutionMode.REMOTE_SSH, "captured", fileAccess, null, null,
            checkSource = { if (!current) throw CancellationException("Source changed") }
        )
        every { fileAccess.copyToLocal(path) } returns copy
        every { fileAccess.toDisplayPath(path) } answers { current = false; path }
        val failure = runCatching { withContext(execution) { viewImage() } }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertTrue(copy.isFile)
    }

    private suspend fun viewImage(detail: String? = null): ToolResult {
        val args = mutableMapOf<String, JsonElement>("images" to JsonArray(listOf(JsonPrimitive(path))))
        if (detail != null) args["detail"] = JsonPrimitive(detail)
        return tool.executeWithContext(
            args,
            AgentContext(currentFile = null, selectedCode = null, projectRoot = "/root/workspace", language = null)
        )
    }

    private fun bitmapFile(name: String, format: Bitmap.CompressFormat, width: Int = 8, height: Int = 8): File {
        val file = temporary.newFile(name)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.rgb(30, 90, 160))
            file.outputStream().use { assertTrue(bitmap.compress(format, 100, it)) }
        } finally {
            bitmap.recycle()
        }
        return file
    }

    private fun setFileSize(file: File, size: Long) {
        assertTrue(file.length() < size)
        RandomAccessFile(file, "rw").use { it.setLength(size) }
    }

    private fun successImage(result: ToolResult): AgentImage {
        assertTrue("Expected image result, got ${result.javaClass.simpleName}", result is ToolResult.Success)
        return (result as ToolResult.Success).images.single()
    }

    private fun assertError(code: String, result: ToolResult) {
        assertTrue(result.toString(), result is ToolResult.Error)
        assertEquals(code, (result as ToolResult.Error).code)
    }

    private fun imageBytes(image: AgentImage): ByteArray = Base64.decode(image.base64Data, Base64.DEFAULT)

    private fun assertDimensions(image: AgentImage, width: Int, height: Int) {
        val bytes = imageBytes(image)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        assertEquals(width, options.outWidth)
        assertEquals(height, options.outHeight)
        assertEquals(image.mimeType, options.outMimeType)
    }
}
