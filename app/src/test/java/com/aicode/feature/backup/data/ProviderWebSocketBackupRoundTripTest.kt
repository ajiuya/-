package com.aicode.feature.backup.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.aicode.core.security.KeystoreCipher
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.backup.domain.BackupMetadata
import com.aicode.feature.backup.domain.BackupOptions
import com.aicode.feature.backup.domain.BackupSnapshot
import com.aicode.feature.backup.domain.ProviderDto
import com.aicode.feature.backup.domain.RestoreStats
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.settings.data.local.entity.AIProviderEntity
import com.aicode.feature.settings.data.repository.AIProviderRepositoryImpl
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ProviderType
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.inject.Provider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class ProviderWebSocketBackupRoundTripTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val databases = mutableListOf<AgentDatabase>()
    private lateinit var source: Fixture
    private lateinit var destination: Fixture
    private val options = BackupOptions(
        providers = true, remoteConnections = false, chatHistory = false,
        mcpServers = false, permissionRules = false, appSettings = false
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
    fun directEntityRowsRoundTripBothFlagsThroughStreamedMetadataAndSnapshotArchives() = runBlocking {
        val rows = flagPairs().mapIndexed { index, (responseApi, webSocket) ->
            AIProviderEntity(
                id = "provider-$index", name = "Fixture $index", type = "OPENAI",
                apiKey = KeystoreCipher.encryptString("fixture-key-$index"), baseUrl = "https://fixture.test/v1",
                defaultModel = "model", models = "model\nsecond", selectedModel = "second", sortOrder = index,
                useFullUrl = true, useResponseApi = responseApi, anthropicCacheBreakpoints = false,
                openaiChatCacheKey = true, dashboardScriptPath = "panel.py", dashboardRefreshInterval = 11,
                keySwitchStatusCodes = "429,503", maxConcurrentRequests = 7, useResponseWebSocket = webSocket
            )
        }
        source.database.aiProviderDao().insertAllProviders(rows)
        val expectedConfigs = source.repository.getAllProviders().first()
        val streamed = export(source)
        val metadataText = readMetadata(streamed)
        val metadata = json.decodeFromString<BackupMetadata>(metadataText)
        assertEquals(AgentDatabase.SCHEMA_VERSION, metadata.schemaVersion)
        assertEquals(flagPairs(), metadata.providers.map { it.useResponseApi to it.useResponseWebSocket })
        val wireProviders = json.parseToJsonElement(metadataText).jsonObject.getValue("providers") as JsonArray
        rows.zip(wireProviders).forEach { (row, wire) ->
            assertEquals(JsonPrimitive(row.useResponseApi), wire.jsonObject["useResponseApi"])
            assertEquals(JsonPrimitive(row.useResponseWebSocket), wire.jsonObject["useResponseWebSocket"])
        }
        val snapshot = BackupSnapshot(schemaVersion = metadata.schemaVersion, createdAt = metadata.createdAt, providers = metadata.providers)
        val snapshotText = json.encodeToString(BackupSnapshot.serializer(), snapshot)
        assertEquals(snapshot, json.decodeFromString<BackupSnapshot>(snapshotText))
        val legacy = tarGz("snapshot.json", snapshotText)

        for (archive in listOf(streamed, legacy)) {
            assertEquals(RestoreStats(providers = rows.size), restore(archive))
            assertEquals(rows, destination.database.aiProviderDao().getAllProvidersOnce())
            assertEquals(expectedConfigs, destination.repository.getAllProviders().first())
            assertEquals(metadata.providers, json.decodeFromString<BackupMetadata>(readMetadata(export(destination))).providers)
        }
    }

    @Test
    fun repositoryConfigurationsRoundTripTrueAndFalseThroughBothRealBackupMappings() = runBlocking {
        val configs = flagPairs().mapIndexed { index, (responseApi, webSocket) ->
            AIProviderConfig(
                id = "provider-$index", name = "Fixture $index", type = ProviderType.OPENAI,
                apiKey = "fixture-key-$index", baseUrl = "https://fixture.test/v1", defaultModel = "model",
                useResponseApi = responseApi, maxConcurrentRequests = 3, useResponseWebSocket = webSocket
            )
        }
        configs.forEach { source.repository.saveProvider(it) }
        val streamed = export(source)
        val metadata = json.decodeFromString<BackupMetadata>(readMetadata(streamed))
        assertEquals(flagPairs(), metadata.providers.map { it.useResponseApi to it.useResponseWebSocket })
        val snapshot = BackupSnapshot(schemaVersion = metadata.schemaVersion, createdAt = 1, providers = metadata.providers)
        for (archive in listOf(streamed, tarGz("snapshot.json", json.encodeToString(BackupSnapshot.serializer(), snapshot)))) {
            assertEquals(RestoreStats(providers = configs.size), restore(archive))
            assertEquals(configs.mapIndexed { index, config -> config.copy(sortOrder = index) }, destination.repository.getAllProviders().first())
            assertEquals(source.database.aiProviderDao().getAllProvidersOnce(), destination.database.aiProviderDao().getAllProvidersOnce())
        }
    }

    @Test
    fun legacyMissingWebSocketFieldDefaultsToFalseInDtoAndBothArchiveFormats() = runBlocking {
        for (responseApi in listOf(false, true)) {
            val provider = """{"id":"legacy","name":"Legacy","type":"OPENAI","apiKey":"","baseUrl":"https://fixture.test","defaultModel":"model","useResponseApi":$responseApi}"""
            val dto = json.decodeFromString<ProviderDto>(provider)
            assertFalse(dto.useResponseWebSocket)
            assertEquals(responseApi, dto.useResponseApi)
            val document = """{"schemaVersion":73,"createdAt":1,"providers":[$provider]}"""
            assertFalse(json.decodeFromString<BackupMetadata>(document).providers.single().useResponseWebSocket)
            assertFalse(json.decodeFromString<BackupSnapshot>(document).providers.single().useResponseWebSocket)
            for (name in listOf("metadata.json", "snapshot.json")) {
                assertEquals(RestoreStats(providers = 1), restore(tarGz(name, document)))
                val row = destination.database.aiProviderDao().getProviderById("legacy")!!
                assertFalse(row.useResponseWebSocket)
                assertEquals(responseApi, row.useResponseApi)
                val config = destination.repository.getProviderById("legacy")!!
                assertFalse(config.useResponseWebSocket)
                assertEquals(responseApi, config.useResponseApi)
            }
        }
    }

    private fun flagPairs(): List<Pair<Boolean, Boolean>> = listOf(false to false, false to true, true to false, true to true)

    private suspend fun export(fixture: Fixture): ByteArray = ByteArrayOutputStream().also {
        fixture.manager.export(null, options, it)
    }.toByteArray()

    private suspend fun restore(archive: ByteArray): RestoreStats = destination.manager.import(
        ByteArrayInputStream(archive), null, selectedWorkspaces = emptySet(), selectedPluginIds = emptySet()
    ).getOrThrow()

    private fun readMetadata(bytes: ByteArray): String = TarArchiveInputStream(
        GzipCompressorInputStream(ByteArrayInputStream(bytes))
    ).use { tar ->
        assertEquals("metadata.json", tar.nextEntry?.name)
        val result = String(tar.readBytes(), Charsets.UTF_8)
        assertTrue(tar.nextEntry == null)
        result
    }

    private fun tarGz(name: String, text: String): ByteArray = ByteArrayOutputStream().also { output ->
        TarArchiveOutputStream(GzipCompressorOutputStream(output)).use { tar ->
            val bytes = text.toByteArray(Charsets.UTF_8)
            tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
            tar.write(bytes)
            tar.closeArchiveEntry()
        }
    }.toByteArray()

    private fun fixture(name: String): Fixture {
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns temporary.newFolder("$name-cache")
        every { context.filesDir } returns temporary.newFolder("$name-files")
        val database = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AgentDatabase::class.java)
            .allowMainThreadQueries().build().also { databases += it }
        val plugins = mockk<PluginManager> { every { snapshot } returns MutableStateFlow(PluginSnapshot()) }
        val repository = AIProviderRepositoryImpl(database.aiProviderDao(), database, Provider { plugins })
        val manager = BackupManagerImpl(
            context = context, aiProviderDao = database.aiProviderDao(), remoteConnectionDao = database.remoteConnectionDao(),
            chatSessionDao = database.chatSessionDao(), agentMessageDao = database.agentMessageDao(), todoItemDao = database.todoItemDao(),
            mcpConfigRepository = mockk(relaxed = true), mcpManager = mockk(relaxed = true), permissionRulesRepository = mockk(relaxed = true),
            themeSettingsRepository = mockk(relaxed = true), keepaliveSettingsRepository = mockk(relaxed = true), liveNotificationSettingsRepository = mockk(relaxed = true),
            approvalNotificationSettingsRepository = mockk(relaxed = true), screenOnSettingsRepository = mockk(relaxed = true), agentSoundSettingsRepository = mockk(relaxed = true),
            generalSettingsRepository = mockk(relaxed = true), logSettingsRepository = mockk(relaxed = true), visionModelSettingsRepository = mockk(relaxed = true),
            compactionModelSettingsRepository = mockk(relaxed = true), syncSettingsRepository = mockk(relaxed = true), workspaceRepository = mockk(relaxed = true),
            backgroundSettingsRepository = mockk(relaxed = true), chatBubbleSettingsRepository = mockk(relaxed = true), subAgentInteractionDao = database.subAgentInteractionDao(),
            projectMemoryJournal = mockk(relaxed = true), recoveryRepository = mockk(relaxed = true), agentDatabase = database,
            pluginArchives = mockk(relaxed = true), backupContent = mockk(relaxed = true)
        )
        return Fixture(database, repository, manager)
    }

    private data class Fixture(val database: AgentDatabase, val repository: AIProviderRepositoryImpl, val manager: BackupManagerImpl)
}
