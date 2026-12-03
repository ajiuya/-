package com.aicode.feature.backup.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.aicode.core.security.KeystoreCipher
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.data.local.entity.AgentMessageEntity
import com.aicode.feature.agent.data.local.entity.ChatSessionEntity
import com.aicode.feature.agent.domain.memory.ProjectMemoryJournal
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.backup.domain.AgentMessageDto
import com.aicode.feature.backup.domain.BackupMetadata
import com.aicode.feature.backup.domain.BackupOptions
import com.aicode.feature.backup.domain.BackupSnapshot
import com.aicode.feature.backup.domain.ProviderDto
import com.aicode.feature.backup.domain.RestoreStats
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.settings.data.repository.AIProviderRepositoryImpl
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.inject.Provider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ProviderStatsBackupRoundTripTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val databases = mutableListOf<AgentDatabase>()
    private lateinit var source: Fixture
    private lateinit var destination: Fixture
    private val options = BackupOptions(
        providers = true, remoteConnections = false, chatHistory = true,
        mcpServers = false, permissionRules = false, appSettings = false
    )
    private val message = AgentMessageEntity(
        id = "message", sessionId = "session", role = "ASSISTANT", content = "Fixture reply", timestamp = 123,
        toolCallsJson = "[]", reasoning = "Fixture reasoning", signature = "Fixture signature", attachmentsJson = "[]",
        isCompacted = true, isContextSummary = false, isCompactionMarker = false,
        inputTokens = 12_345, outputTokens = 456, cachedInputTokens = 7_890,
        thinkingBlocksJson = "[{\"type\":\"redacted_thinking\",\"data\":\"fixture\"}]",
        isContextExcluded = false, compactedBySummaryId = "summary", contextInputTokens = 14_000,
        contextInputBudget = 100_000, contextEstimated = false, contextBreakdownJson = "{\"chatTokens\":14000}",
        toolActionTitle = "Fixture title", toolStartedAtMs = 10, toolDurationMs = 20, turnDurationMs = 30,
        modelInputSnapshotJson = "{\"fixture\":\"snapshot\"}", continuationOfMessageId = "earlier", continuationDraft = "Fixture draft",
        ttfbMillis = 123, generationWindowMillis = 4_567
    )

    @Before
    fun setUp() {
        mockkObject(KeystoreCipher)
        every { KeystoreCipher.encryptString(any()) } answers {
            firstArg<String>().let { if (it.isEmpty()) it else "fixture-encrypted:$it" }
        }
        every { KeystoreCipher.decryptString(any()) } answers { firstArg<String>().removePrefix("fixture-encrypted:") }
        source = fixture("source")
        destination = fixture("destination")
    }

    @After
    fun tearDown() {
        try {
            databases.forEach { it.close() }
        } finally {
            unmockkObject(KeystoreCipher)
        }
    }

    @Test
    fun repositoryPersistsUnlimitedAndEveryPositiveIntAndSanitizesNegativeValues() = runBlocking {
        val initial = provider()
        assertEquals(0, initial.maxConcurrentRequests)
        for (limit in listOf(0, 1, 128, 1_000_001, Int.MAX_VALUE, -1, Int.MIN_VALUE)) {
            source.repository.saveProvider(initial.copy(maxConcurrentRequests = limit))
            val expected = limit.coerceAtLeast(0)
            assertEquals(expected, source.database.aiProviderDao().getProviderById(initial.id)!!.maxConcurrentRequests)
            assertEquals(initial.copy(sortOrder = 0, maxConcurrentRequests = expected), source.repository.getProviderById(initial.id))
        }
        val negative = source.database.aiProviderDao().getProviderById(initial.id)!!.copy(maxConcurrentRequests = -7)
        source.database.aiProviderDao().insertProvider(negative)
        assertEquals(0, source.repository.getProviderById(initial.id)!!.maxConcurrentRequests)
        assertEquals(negative, source.database.aiProviderDao().getProviderById(initial.id))
    }

    @Test
    fun streamedArchiveRoundTripsProviderLimitTokensTimingAndEveryExistingMessageField() = runBlocking {
        val expected = seed()
        val archive = export()
        val entries = readArchive(archive)
        val metadata = json.decodeFromString<BackupMetadata>(entries.getValue("metadata.json"))
        assertEquals(AgentDatabase.SCHEMA_VERSION, metadata.schemaVersion)
        assertEquals(Int.MAX_VALUE, metadata.providers.single().maxConcurrentRequests)
        val dtos = entries.getValue("messages.jsonl").lineSequence().filter { it.isNotBlank() }
            .map { json.decodeFromString<AgentMessageDto>(it) }.toList()
        expected.zip(dtos).forEach { (entity, dto) -> assertStats(entity, dto) }
        assertEquals(expected.size, dtos.size)

        assertEquals(RestoreStats(providers = 1, chatSessions = 1, agentMessages = expected.size), restore(archive))
        assertEquals(provider().copy(sortOrder = 0, maxConcurrentRequests = Int.MAX_VALUE), destination.repository.getProviderById("provider"))
        assertEquals(expected, destination.database.agentMessageDao().getMessagesBySessionOnce("session"))
    }

    @Test
    fun snapshotArchiveRoundTripsTheSameProviderAndMessageFieldsThroughRealMappings() = runBlocking {
        val expected = seed()
        val entries = readArchive(export())
        val metadata = json.decodeFromString<BackupMetadata>(entries.getValue("metadata.json"))
        val dtos = entries.getValue("messages.jsonl").lineSequence().filter { it.isNotBlank() }
            .map { json.decodeFromString<AgentMessageDto>(it) }.toList()
        val snapshot = BackupSnapshot(
            schemaVersion = 72, createdAt = 1, providers = metadata.providers,
            chatSessions = listOf(com.aicode.feature.backup.domain.ChatSessionDto("session", "Fixture chat", 1, 2)),
            agentMessages = dtos
        )
        val serialized = json.encodeToString(BackupSnapshot.serializer(), snapshot)
        assertEquals(snapshot, json.decodeFromString<BackupSnapshot>(serialized))

        assertEquals(RestoreStats(providers = 1, chatSessions = 1, agentMessages = expected.size), restore(tarGz(mapOf("snapshot.json" to serialized))))
        assertEquals(Int.MAX_VALUE, destination.repository.getProviderById("provider")!!.maxConcurrentRequests)
        assertEquals(expected, destination.database.agentMessageDao().getMessagesBySessionOnce("session"))
    }

    @Test
    fun singleSessionExportUsesTheSameStatsMappingWithoutExportingProviders() = runBlocking {
        val expected = seed()
        val output = ByteArrayOutputStream()
        source.manager.exportSession("session", output)
        val archive = output.toByteArray()
        val entries = readArchive(archive)
        val metadata = json.decodeFromString<BackupMetadata>(entries.getValue("metadata.json"))
        assertEquals(AgentDatabase.SCHEMA_VERSION, metadata.schemaVersion)
        assertTrue(metadata.providers.isEmpty())

        assertEquals(RestoreStats(chatSessions = 1, agentMessages = expected.size), restore(archive))
        assertEquals(expected, destination.database.agentMessageDao().getMessagesBySessionOnce("session"))
        assertTrue(destination.database.aiProviderDao().getAllProvidersOnce().isEmpty())
    }

    @Test
    fun oldMissingFieldsAndExplicitNullTimingRestoreUnknownTimingAndZeroTokensInBothFormats() = runBlocking {
        for (extra in listOf("", ",\"maxConcurrentRequests\":null")) {
            for (timing in listOf("", ",\"ttfbMillis\":null,\"generationWindowMillis\":null")) {
                val providerJson = """{"id":"legacy-provider","name":"Legacy","type":"OPENAI","apiKey":"","baseUrl":"https://fixture.test","defaultModel":"model"$extra}"""
                val messageJson = """{"id":"legacy-message","sessionId":"legacy-session","role":"ASSISTANT","content":"Keep legacy reply","timestamp":1$timing}"""
                val providerDto = json.decodeFromString<ProviderDto>(providerJson)
                val messageDto = json.decodeFromString<AgentMessageDto>(messageJson)
                assertNull(providerDto.maxConcurrentRequests)
                assertStats(AgentMessageEntity("legacy-message", "legacy-session", "ASSISTANT", "Keep legacy reply", 1), messageDto)
                val archives = listOf(
                    tarGz(mapOf("metadata.json" to """{"schemaVersion":71,"createdAt":1,"providers":[$providerJson]}""", "messages.jsonl" to "$messageJson\n")),
                    tarGz(mapOf("snapshot.json" to """{"schemaVersion":71,"createdAt":1,"providers":[$providerJson],"agentMessages":[$messageJson]}"""))
                )
                for (archive in archives) {
                    assertEquals(RestoreStats(providers = 1, agentMessages = 1), restore(archive))
                    assertEquals(0, destination.database.aiProviderDao().getProviderById("legacy-provider")!!.maxConcurrentRequests)
                    assertEquals(0, destination.repository.getProviderById("legacy-provider")!!.maxConcurrentRequests)
                    val restored = destination.database.agentMessageDao().getMessageById("legacy-message")!!
                    assertEquals(AgentMessageEntity("legacy-message", "legacy-session", "ASSISTANT", "Keep legacy reply", 1), restored)
                    assertNull(restored.toUIMessage().ttfbMillis)
                    assertNull(restored.toUIMessage().generationWindowMillis)
                }
            }
        }
    }

    @Test
    fun futureSchemaStillRejectsBothArchiveFormatsBeforeAnyDatabaseRestore() = runBlocking {
        val next = AgentDatabase.SCHEMA_VERSION + 1
        val metadata = """{"schemaVersion":$next,"createdAt":1,"providers":[{"id":"future","name":"Future","type":"OPENAI","apiKey":"","baseUrl":"","defaultModel":"","maxConcurrentRequests":7}]}"""
        for (entry in listOf("metadata.json", "snapshot.json")) {
            val archive = tarGz(mapOf(entry to metadata))
            val preview = destination.manager.previewImport(ByteArrayInputStream(archive), null)
            assertTrue(preview.isFailure)
            assertTrue(preview.exceptionOrNull() is IllegalStateException)
            val result = destination.manager.import(ByteArrayInputStream(archive), null)
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertTrue(result.exceptionOrNull()!!.message.orEmpty().contains("v$next"))
            assertTrue(destination.database.aiProviderDao().getAllProvidersOnce().isEmpty())
            assertTrue(destination.database.agentMessageDao().getMessagesBySessionOnce("session").isEmpty())
        }
    }

    private suspend fun seed(): List<AgentMessageEntity> {
        source.repository.saveProvider(provider().copy(maxConcurrentRequests = Int.MAX_VALUE))
        source.database.chatSessionDao().upsert(ChatSessionEntity("session", "Fixture chat", 1, 2))
        return listOf(
            message,
            message.copy(id = "zero", timestamp = 124, ttfbMillis = 0, generationWindowMillis = 0, inputTokens = 0, outputTokens = 0, cachedInputTokens = 0),
            message.copy(id = "unknown", timestamp = 125, ttfbMillis = null, generationWindowMillis = null),
            message.copy(id = "mixed", timestamp = 126, ttfbMillis = 7, generationWindowMillis = null),
            message.copy(id = "max", timestamp = 127, ttfbMillis = Int.MAX_VALUE, generationWindowMillis = Int.MAX_VALUE)
        ).also { source.database.agentMessageDao().insertAll(it) }
    }

    private fun assertStats(expected: AgentMessageEntity, actual: AgentMessageDto) {
        assertEquals(expected.ttfbMillis, actual.ttfbMillis)
        assertEquals(expected.generationWindowMillis, actual.generationWindowMillis)
        assertEquals(expected.inputTokens, actual.inputTokens)
        assertEquals(expected.outputTokens, actual.outputTokens)
        assertEquals(expected.cachedInputTokens, actual.cachedInputTokens)
    }

    private suspend fun export(): ByteArray = ByteArrayOutputStream().also { source.manager.export(null, options, it) }.toByteArray()

    private suspend fun restore(archive: ByteArray): RestoreStats = destination.manager.import(
        ByteArrayInputStream(archive), null, selectedWorkspaces = emptySet(), selectedPluginIds = emptySet()
    ).getOrThrow()

    private fun readArchive(bytes: ByteArray): Map<String, String> = linkedMapOf<String, String>().apply {
        TarArchiveInputStream(GzipCompressorInputStream(ByteArrayInputStream(bytes))).use { tar ->
            var entry = tar.nextEntry
            while (entry != null) {
                put(entry.name, String(tar.readBytes(), Charsets.UTF_8))
                entry = tar.nextEntry
            }
        }
    }

    private fun tarGz(entries: Map<String, String>): ByteArray = ByteArrayOutputStream().also { output ->
        TarArchiveOutputStream(GzipCompressorOutputStream(output)).use { tar ->
            entries.forEach { (name, text) ->
                val bytes = text.toByteArray(Charsets.UTF_8)
                tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
    }.toByteArray()

    private fun provider() = AIProviderConfig(
        id = "provider", name = "Fixture provider", type = ProviderType.OPENAI, apiKey = "fixture-key",
        baseUrl = "https://fixture.test", defaultModel = "model", selectedModel = "model"
    )

    private fun fixture(name: String): Fixture {
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns temporary.newFolder("$name-cache")
        every { context.filesDir } returns temporary.newFolder("$name-files")
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AgentDatabase::class.java)
            .allowMainThreadQueries().build().also { databases += it }
        val plugins = mockk<PluginManager> { every { snapshot } returns MutableStateFlow(PluginSnapshot()) }
        val repository = AIProviderRepositoryImpl(database.aiProviderDao(), database, Provider { plugins })
        val workspaces = mockk<WorkspaceRepository> { every { currentPath() } returns "" }
        val journal = mockk<ProjectMemoryJournal>(relaxed = true) {
            every { exportHistory() } returns """{"schemaVersion":1,"projects":[],"entries":[],"archives":[]}"""
            every { historyVersion() } returns "fixture-history"
        }
        val manager = BackupManagerImpl(
            context = context, aiProviderDao = database.aiProviderDao(), remoteConnectionDao = database.remoteConnectionDao(),
            chatSessionDao = database.chatSessionDao(), agentMessageDao = database.agentMessageDao(), todoItemDao = database.todoItemDao(),
            mcpConfigRepository = mockk(relaxed = true), mcpManager = mockk(relaxed = true), permissionRulesRepository = mockk(relaxed = true),
            themeSettingsRepository = mockk(relaxed = true), keepaliveSettingsRepository = mockk(relaxed = true), liveNotificationSettingsRepository = mockk(relaxed = true),
            approvalNotificationSettingsRepository = mockk(relaxed = true), screenOnSettingsRepository = mockk(relaxed = true), agentSoundSettingsRepository = mockk(relaxed = true),
            generalSettingsRepository = mockk(relaxed = true), logSettingsRepository = mockk(relaxed = true), visionModelSettingsRepository = mockk(relaxed = true),
            compactionModelSettingsRepository = mockk(relaxed = true), syncSettingsRepository = mockk(relaxed = true), workspaceRepository = workspaces,
            backgroundSettingsRepository = mockk(relaxed = true), chatBubbleSettingsRepository = mockk(relaxed = true), subAgentInteractionDao = database.subAgentInteractionDao(),
            projectMemoryJournal = journal, recoveryRepository = RecoveryRepository(database.agentRecoveryDao()), agentDatabase = database,
            pluginArchives = mockk(relaxed = true), backupContent = mockk(relaxed = true)
        )
        return Fixture(database, repository, manager)
    }

    private data class Fixture(val database: AgentDatabase, val repository: AIProviderRepositoryImpl, val manager: BackupManagerImpl)
}
