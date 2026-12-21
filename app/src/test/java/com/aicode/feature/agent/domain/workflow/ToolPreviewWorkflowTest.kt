package com.aicode.feature.agent.domain.workflow

import android.content.Context
import android.os.SystemClock
import com.aicode.R
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.notification.AgentEventInjector
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.OpenAIAdapter
import com.aicode.feature.agent.domain.provider.ProviderRequestConcurrencyLimiter
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.StreamingAgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolOutputStore
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.ToolStreamEvent
import com.aicode.feature.agent.domain.tool.file.SendFileTool
import com.aicode.feature.agent.domain.tool.toTransportString
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.ExecutionMode
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.workspace.domain.FileAccessProvider
import com.aicode.feature.workspace.domain.WorkspaceExecutionContext
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.Base64

class ToolPreviewWorkflowTest {
    @get:Rule val temporary = TemporaryFolder()
    private val registry = mockk<ToolRegistry>()
    private val providers = mockk<AIProviderRepository>()
    private val prompts = mockk<SystemPromptProvider>()
    private val permissions = mockk<ToolPermissionManager>()
    private val policy = mockk<ToolPermissionPolicyEngine>()
    private val compactor = mockk<ContextCompactor>()
    private val outputStore = mockk<ToolOutputStore>()
    private val metadata = mockk<ModelMetadataService>()
    private val compactionSettings = mockk<CompactionModelSettingsRepository>()
    private val defaultSettings = mockk<DefaultModelSettingsRepository>()
    private val files = mockk<FileAccessProvider>()
    private val app = mockk<Context>()
    private val hooks = mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true)
    private val requests = mutableListOf<List<AgentMessage>>()
    private lateinit var workflow: StatefulAgentWorkflow

    @Before
    fun prepare() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        mockkObject(FileLogger)
        every { FileLogger.memoryCheckpoint(any(), any(), any(), any()) } returns Unit
        mockkConstructor(OpenAIAdapter::class)
        every { prompts.build(any()) } returns "system"
        every { app.cacheDir } returns temporary.root
        every { app.getString(any()) } returns "Deferred until plan approval"
        coEvery { defaultSettings.getDefaultProviderId() } returns "provider"
        coEvery { defaultSettings.getDefaultModel() } returns "model"
        coEvery { providers.getProviderById("provider") } returns AIProviderConfig(
            id = "provider", name = "test", type = ProviderType.OPENAI, apiKey = "test-key",
            baseUrl = "https://example.invalid", defaultModel = "model", models = listOf("model")
        )
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata("model", contextTokens = 100_000, supportsVision = true)
        coEvery { compactionSettings.getCompactionProviderId() } returns ""
        coEvery { compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            CompactionResult(firstArg<List<AgentMessage>>(), false)
        }
        coEvery { policy.evaluate(any(), any(), any(), any()) } returns ToolPermissionPolicyEngine.EvalResult(ToolPermissionPolicyEngine.Verdict.ALLOW)
        every { outputStore.process(any(), any(), any()) } answers { thirdArg<ToolResult>() }
        coEvery { hooks.beforeTool(any(), any(), any()) } answers { com.aicode.feature.plugin.runtime.PluginBeforeTool(thirdArg()) }
        coEvery { hooks.afterTool(any(), any(), any()) } answers { thirdArg() }
        workflow = StatefulAgentWorkflow(
            toolRegistry = registry, aiProviderRepository = providers,
            providerFactory = com.aicode.feature.agent.domain.provider.ProviderInstanceFactory(
                mockk(), mockk(), mockk(), metadata, mockk(relaxed = true),
                mockk { every { activeEntry(any(), any()) } returns ProviderKey("test-key") },
                ProviderRequestConcurrencyLimiter(),
                webSocketClient = mockk<okhttp3.OkHttpClient>(relaxed = true),
                httpHooks = javax.inject.Provider { mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true) }
            ),
            promptProvider = prompts, permissionManager = permissions, policyEngine = policy, contextCompactor = compactor,
            toolOutputStore = outputStore, modelMetadataService = metadata, compactionModelSettingsRepository = compactionSettings,
            titleModelSettingsRepository = mockk(), defaultModelSettingsRepository = defaultSettings,
            generalSettingsRepository = mockk(relaxed = true),
            sessionUseCase = mockk { coEvery { getSessionById(any()) } returns null }, messagePersistenceUseCase = mockk(),
            checkpointManager = mockk(relaxed = true), llmCallRecordDao = mockk(relaxed = true),
            agentNotificationCenter = AgentNotificationCenter(), eventInjector = mockk<AgentEventInjector>(),
            fileAccess = files, appContext = app, rootCommandManager = mockk(),
            shizukuManager = mockk(),
            recoveryRepository = mockk(relaxed = true),
            pluginHooks = hooks,
            workspaceExecutionContextFactory = mockk {
                coEvery { freeze(any(), any()) } returns WorkspaceExecutionContext(
                    ExecutionMode.LOCAL_PROOT, "preview-test", files, null, null
                ) {}
            }
        )
    }

    @After
    fun cleanup() {
        unmockkConstructor(OpenAIAdapter::class)
        unmockkObject(FileLogger)
        unmockkStatic(SystemClock::class)
    }

    private val image = AgentImage("image/png", Base64.getEncoder().encodeToString(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)), "/original/tool-image.png")

    private open class ImageTool(override val name: String, protected val result: ToolResult) : AgentTool() {
        override val description = "test returned image"
        override val parameters = emptyMap<String, ToolParameter>()
        var executions = 0
        override suspend fun execute(args: Map<String, JsonElement>): ToolResult { executions++; return result }
    }

    private class StreamImageTool(name: String, result: ToolResult) : ImageTool(name, result), StreamingAgentTool {
        override fun executeStream(args: Map<String, JsonElement>, context: AgentContext): Flow<ToolStreamEvent> {
            executions++
            return flowOf(ToolStreamEvent.Completed(result))
        }
    }

    private suspend fun execute(
        vararg tools: AgentTool,
        args: Map<String, JsonElement> = emptyMap()
    ): List<AgentEvent.ToolCallFinished> {
        tools.forEach { tool -> every { registry.getTool(tool.name) } returns tool }
        val calls = tools.mapIndexed { index, tool -> ToolCall("call-$index", tool.name, args) }
        val responses = ArrayDeque(listOf(AIResponse("", calls), AIResponse("done")))
        every { anyConstructed<OpenAIAdapter>().completeStream(any(), any(), any(), any()) } answers {
            requests += secondArg<List<AgentMessage>>().toList()
            flowOf<AIStreamChunk>(AIStreamChunk.Final(responses.removeFirst()))
        }
        val events = mutableListOf<AgentEvent.ToolCallFinished>()
        workflow.executeEvents("test", AgentContext(null, null, "/project", null, sessionId = "parent"), tools.toList()).collect { event ->
            when (event) {
                is AgentEvent.AssistantText -> event.persisted?.complete(Unit)
                is AgentEvent.ToolCallFinished -> { events += event; event.persisted?.complete(Unit) }
                is AgentEvent.Failed -> error(event.error)
                else -> Unit
            }
        }
        return events
    }

    private val html = "<p>private-preview-body</p>"

    private val htmlCard by lazy {
        val original = temporary.newFile("source.copy").apply { writeText(html) }
        AgentAttachment("page.html", "~/workspace/site/page.html", original.absolutePath, "text/plain", original.length(), false)
    }
    private val htmlCache get() = File(app.cacheDir, ToolHtmlPreviewCache.DIRECTORY)
    private val htmlCacheFiles get() = if (htmlCache.exists()) requireNotNull(htmlCache.listFiles()) else emptyArray<File>()

    private suspend fun executeHtml(native: Boolean = true, name: String? = null): AgentEvent.ToolCallFinished =
        executeFiles(listOf(htmlCard), name?.let { listOf(it) }, native)

    private fun htmlPages(directory: String = "~/workspace/site") = List(10) { index ->
        val original = temporary.newFile("source-$index.copy").apply { writeText("<p>private-preview-body-$index</p>") }
        val name = "page-$index.html"
        AgentAttachment(name, "$directory/$name", original.absolutePath, "text/plain", original.length(), false)
    }

    private suspend fun executeFiles(
        cards: List<AgentAttachment>, names: List<String>? = null, native: Boolean = true
    ): AgentEvent.ToolCallFinished {
        every { FileLogger.i(any(), any()) } returns Unit
        cards.distinctBy { it.containerPath }.forEach { card ->
            val path = card.containerPath
            every { files.exists(path) } returns true
            every { files.isFile(path) } returns true
            every { files.fileSize(path) } returns card.sizeBytes
            every { files.toDisplayPath(path) } returns path
            every { files.copyToLocal(path) } returns File(card.localPath)
        }
        val sendFile = SendFileTool(files, mockk {
            every { sendFileMaxSizeMbFlow } returns flowOf(1)
            coEvery { sendFileMaxSizeMb() } returns 1
        })
        val args = buildMap {
            put("paths", JsonArray(cards.map { JsonPrimitive(it.containerPath) }))
            if (names != null) put("names", JsonArray(names.map { JsonPrimitive(it) }))
        }
        val tool = if (native) sendFile else ImageTool(sendFile.name, sendFile.execute(args))
        return execute(tool, args = args).single()
    }

    private suspend fun sendHtml(native: Boolean = true, localHtml: String = html): AgentEvent.ToolCallFinished {
        val event = executeHtml(native)
        assertFalse(event.result, event.isError)
        val card = event.attachments.single()
        assertEquals(htmlCard, card.copy(inlineHtmlId = null))
        assertEquals(localHtml, File(card.localPath).readText())

        val message = requests.last().filterIsInstance<AgentMessage.ToolResultMessage>().single()
        assertEquals(event.id, message.id)
        assertEquals(event.result, message.result)
        assertTrue(message.images.isEmpty())
        for (text in listOfNotNull(message.result, message.modelResult)) {
            assertTrue(text.contains(htmlCard.containerPath))
            assertFalse(text.contains("local_path"))
            assertFalse(text.contains(temporary.root.absolutePath))
            assertFalse(text.contains("private-preview-body"))
            assertFalse(text.contains(ToolHtmlPreviewCache.DIRECTORY))
            card.inlineHtmlId?.let { assertFalse(text.contains(it)) }
        }
        return event
    }

    private fun assertOpensSentHtml(event: AgentEvent.ToolCallFinished) {
        val card = event.attachments.single()
        requireNotNull(ToolHtmlPreviewCache.open(app.cacheDir, "parent", "tool_${event.id}", 0, card)).use { source ->
            assertArrayEquals(html.toByteArray(), source.openRead().use { it.readBytes() })
        }
    }

    @Test
    fun nativeSendFileKeepsOriginalCardAndOpensSentHtmlAfterOriginalChanges() = runBlocking {
        withTimeout(10_000) {
            val event = sendHtml()
            val original = File(event.attachments.single().localPath)
            original.writeText("changed original")
            assertOpensSentHtml(event)
            assertEquals("changed original", original.readText())
        }
    }

    @Test
    fun nativeSendFileOpensSentHtmlWhenAfterToolReplacesItWithSameLengthContent() = runBlocking {
        withTimeout(10_000) {
            val replacement = "<p>changed-preview-body</p>"
            assertEquals(htmlCard.sizeBytes, replacement.toByteArray().size.toLong())
            coEvery { hooks.afterTool(any(), any(), any()) } answers {
                assertTrue(htmlCacheFiles.none { it.extension == "copy" })
                File(htmlCard.localPath).writeText(replacement)
                thirdArg()
            }
            assertOpensSentHtml(sendHtml(localHtml = replacement))
        }
    }

    @Test
    fun nativeSendFileDiscardsHtmlWhenAfterToolThrows() = runBlocking {
        withTimeout(10_000) {
            coEvery { hooks.afterTool(any(), any(), any()) } throws IllegalStateException("afterTool failed")
            val event = executeHtml()
            assertTrue(event.isError)
            assertTrue(event.result.contains("afterTool failed"))
            assertTrue(event.attachments.isEmpty())
            assertTrue(htmlCacheFiles.isEmpty())
        }
    }

    @Test
    fun nativeSendFileDiscardsHtmlWhenAfterToolReturnsError() = runBlocking {
        withTimeout(10_000) {
            val failure = ToolResult.Error("afterTool failed", "AFTER_TOOL_FAILED")
            coEvery { hooks.afterTool(any(), any(), any()) } returns failure
            val event = executeHtml()
            assertTrue(event.isError)
            assertEquals(failure.toTransportString(), event.result)
            assertEquals(listOf(htmlCard), event.attachments)
            assertTrue(htmlCacheFiles.isEmpty())
        }
    }

    @Test
    fun nativeSendFileKeepsCardWithoutCopyWhenHtmlIdWouldExceedAttachmentBudget() = runBlocking {
        withTimeout(10_000) {
            val limit = MessagePersistenceUseCase.MAX_ATTACHMENTS_BYTES
            val padding = limit - Json.encodeToString(listOf(htmlCard)).toByteArray().size
            val name = "页".repeat(padding / 3) + "a".repeat(padding % 3) + htmlCard.fileName
            val expected = listOf(htmlCard.copy(fileName = name))
            assertEquals(limit, Json.encodeToString(expected).toByteArray().size)
            val event = executeHtml(name = name)
            assertFalse(event.result, event.isError)
            assertEquals(expected, event.attachments)
            assertTrue(htmlCacheFiles.isEmpty())
        }
    }

    @Test
    fun nativeSendFileFitsTenHtmlCardsByRestoringOnlyNecessaryFileNames() = runBlocking {
        withTimeout(10_000) {
            val originals = htmlPages()
            val names = "甲乙丙丁戊己庚辛壬癸".map { it.toString().repeat(700) }
            val requested = originals.mapIndexed { i, card -> card.copy(fileName = names[i]) }
            assertNull(MessagePersistenceUseCase.encodeAttachmentsIfFits(requested))

            val event = executeFiles(originals, names)
            assertFalse(event.result, event.isError)
            val cards = event.attachments
            assertEquals(10, cards.size)
            val encoded = requireNotNull(MessagePersistenceUseCase.encodeAttachmentsIfFits(cards))
            assertTrue(encoded.toByteArray().size <= 20_000)
            assertEquals(cards, Json.decodeFromString<List<AgentAttachment>>(encoded))
            val plain = cards.map { it.copy(inlineHtmlId = null) }
            assertTrue(plain.indices.any { plain[it] == originals[it] })
            assertTrue(plain.indices.any { plain[it] == requested[it] })

            val message = requests.last().filterIsInstance<AgentMessage.ToolResultMessage>().single()
            assertEquals(event.result, message.result)
            val data = Json.parseToJsonElement(message.result).jsonObject.getValue("data").jsonObject
            val returned = data.getValue("files").jsonArray
            assertEquals(JsonPrimitive(10), data["file_count"])
            assertEquals(10, returned.size)
            val content = data.getValue("content").jsonPrimitive.content
            cards.forEachIndexed { i, card ->
                assertTrue(plain[i] == originals[i] || plain[i] == requested[i])
                assertEquals(JsonPrimitive(card.fileName), returned[i].jsonObject["name"])
                assertEquals(JsonPrimitive(card.containerPath), returned[i].jsonObject["path"])
                assertTrue(content.contains(card.fileName))
                if (plain[i] == originals[i]) assertFalse(content.contains(names[i]))
                card.inlineHtmlId?.let { assertFalse(message.result.contains(it)) }
            }
            assertFalse(message.result.contains("local_path"))
            assertFalse(message.result.contains(temporary.root.absolutePath))
            assertFalse(message.result.contains("private-preview-body"))
            assertEquals(cards.mapNotNull { it.inlineHtmlId }.sorted(), htmlCacheFiles.map { it.nameWithoutExtension }.sorted())
        }
    }

    @Test
    fun nativeSendFileKeepsShortAliasAndDoesNotMergeCardsAfterNameFallback() = runBlocking {
        withTimeout(10_000) {
            every { app.cacheDir } returns temporary.newFile("blocked-cache")
            val names = listOf("Quarterly report", htmlCard.fileName, "页".repeat(7_000))
            val event = executeFiles(List(names.size) { htmlCard }, names)
            assertFalse(event.result, event.isError)
            assertEquals(listOf(htmlCard.copy(fileName = names.first()), htmlCard, htmlCard), event.attachments)
        }
    }

    @Test
    fun nativeSendFileRejectsWholeBatchWhenPathsAloneExceedAttachmentBudget() = runBlocking {
        withTimeout(10_000) {
            val hint = "Shorten the file paths or send the files in smaller batches."
            every { app.getString(R.string.agent_send_file_metadata_too_large) } returns hint
            val directory = "~/workspace" + ("/" + "长".repeat(75)).repeat(10)
            val originals = htmlPages(directory)
            assertNull(MessagePersistenceUseCase.encodeAttachmentsIfFits(originals))

            val event = executeFiles(originals)
            assertTrue(event.isError)
            assertEquals(ToolResult.Error(hint, "SEND_FILE_METADATA_TOO_LARGE").toTransportString(), event.result)
            assertTrue(event.attachments.isEmpty())
            assertTrue(htmlCacheFiles.isEmpty())
            assertEquals(event.result, requests.last().filterIsInstance<AgentMessage.ToolResultMessage>().single().result)
        }
    }

    @Test
    fun sameNamedToolWithIdenticalSendFileResultKeepsCardWithoutHtmlSnapshot() = runBlocking {
        withTimeout(10_000) {
            val card = sendHtml(native = false).attachments.single()
            assertNull(card.inlineHtmlId)
            assertFalse(htmlCache.exists())
        }
    }

    @Test
    fun nativeSendFileKeepsOriginalCardWhenHtmlCacheIsUnavailable() = runBlocking {
        withTimeout(10_000) {
            every { app.cacheDir } returns temporary.newFile("blocked-cache")
            assertNull(sendHtml().attachments.single().inlineHtmlId)
        }
    }

    @Test
    fun syncAndStreamImagesGetUiAttachmentsWithoutReplayingCachePathsToModelOrRemote() = runBlocking {
        withTimeout(10_000) {
            val result = ToolResult.Success(JsonPrimitive("already returned"), listOf(image))
            val sync = ImageTool("readFile", result)
            val stream = StreamImageTool("browser", result)
            val finished = execute(sync, stream)
            assertEquals(2, finished.size)
            finished.forEach { event ->
                assertFalse(event.isError)
                val attachment = event.attachments.single()
                assertTrue(ToolPreviewImageCache.contains(File(temporary.root, ToolPreviewImageCache.DIRECTORY), attachment.localPath))
                assertFalse(event.result.contains(ToolPreviewImageCache.DIRECTORY))
                assertEquals(result.toTransportString(), event.result)
            }
            assertEquals(2, finished.flatMap { it.attachments }.map { it.localPath }.toSet().size)
            assertEquals(1, sync.executions)
            assertEquals(1, stream.executions)
            assertEquals(listOf(listOf(image), listOf(image)), requests.last().filterIsInstance<AgentMessage.ToolResultMessage>().map { it.images })
            verify(exactly = 0) { files.readBytes(any()) }
            verify(exactly = 0) { files.openRead(any()) }
            verify(exactly = 0) { files.openRead(any(), any()) }
            verify(exactly = 0) { files.writeBytes(any(), any(), any()) }
        }
    }

    @Test
    fun bothToolBranchesUseTheSameCanonicalTrustedAppCacheParent() = runBlocking {
        withTimeout(10_000) {
            val trusted = temporary.newFolder("actual-cache")
            val alias = File(temporary.root, "cache-alias")
            Files.createSymbolicLink(alias.toPath(), trusted.toPath())
            every { app.cacheDir } returns alias
            val result = ToolResult.Success(JsonPrimitive("success"), listOf(image))
            val finished = execute(ImageTool("viewImage", result), StreamImageTool("browser", result))
            assertEquals(2, finished.size)
            val root = File(trusted, ToolPreviewImageCache.DIRECTORY)
            assertTrue(finished.all { ToolPreviewImageCache.contains(root, it.attachments.single().localPath) })
        }
    }

    @Test
    fun cacheFailureDoesNotTurnEitherSuccessfulToolBranchIntoFailure() = runBlocking {
        withTimeout(10_000) {
            every { app.cacheDir } returns temporary.newFile("blocked-cache")
            val result = ToolResult.Success(JsonPrimitive("success"), listOf(image))
            val finished = execute(ImageTool("viewImage", result), StreamImageTool("browser", result))
            assertEquals(2, finished.size)
            assertTrue(finished.none { it.isError })
            assertTrue(finished.all { it.attachments.isEmpty() })
            assertEquals(listOf(listOf(image), listOf(image)), requests.last().filterIsInstance<AgentMessage.ToolResultMessage>().map { it.images })
        }
    }

    @Test
    fun existingExportAttachmentsAreDeduplicatedAndNotCopiedIntoPrivateCache() = runBlocking {
        withTimeout(10_000) {
            val file = """{"path":"~/workspace/generated.png","local_path":"/local/generated.png","name":"generated.png","mime_type":"image/png","size_bytes":8,"is_image":true}"""
            val data = Json.parseToJsonElement("""{"files":[$file,$file]}""")
            val finished = execute(ImageTool("generateImage", ToolResult.Success(data, listOf(image)))).single()
            assertEquals(1, finished.attachments.size)
            assertEquals("/local/generated.png", finished.attachments.single().localPath)
            assertFalse(File(temporary.root, ToolPreviewImageCache.DIRECTORY).exists())
            assertFalse(finished.result.contains("local_path"))
        }
    }
}
