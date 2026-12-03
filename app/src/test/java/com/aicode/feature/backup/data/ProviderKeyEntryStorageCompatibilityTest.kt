package com.aicode.feature.backup.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.aicode.core.security.KeystoreCipher
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.backup.domain.BackupMetadata
import com.aicode.feature.backup.domain.BackupOptions
import com.aicode.feature.backup.domain.RestoreStats
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.settings.data.repository.AIProviderRepositoryImpl
import com.aicode.feature.settings.data.repository.decodeProviderKeys
import com.aicode.feature.settings.data.repository.encodeProviderKeys
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.model.sanitized
import com.google.gson.Gson
import com.google.gson.JsonParser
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
class ProviderKeyEntryStorageCompatibilityTest {
    @get:Rule val temporary = TemporaryFolder()
    private val databases = mutableListOf<AgentDatabase>()
    private val json = Json { ignoreUnknownKeys = true }
    private val keys = listOf(
        ProviderKey("fake-shared-entry", 7, "http://127.0.0.1:18021/first"),
        ProviderKey("fake-shared-entry", 3, "http://127.0.0.1:18022/second")
    )
    private val config = AIProviderConfig(
        id = "entry-storage", name = "Synthetic entry storage", type = ProviderType.OPENAI,
        apiKey = "fake-single", baseUrl = "https://default.example.test/root", defaultModel = "wire-model",
        multiKeyEnabled = true, apiKeys = keys
    )

    @Before
    fun prepare() {
        mockkObject(KeystoreCipher)
        every { KeystoreCipher.encryptString(any()) } answers {
            firstArg<String>().let { if (it.isEmpty()) it else "fixture-encrypted:$it" }
        }
        every { KeystoreCipher.decryptString(any()) } answers { firstArg<String>().removePrefix("fixture-encrypted:") }
    }

    @After
    fun release() {
        try {
            databases.forEach { it.close() }
        } finally {
            unmockkObject(KeystoreCipher)
        }
    }

    @Test
    fun versionOneCodecStoresOnlyValueWeightAndBaseUrlAndRetainsSameTokenEntries() {
        val encoded = encodeProviderKeys(keys)
        assertTrue(encoded.startsWith("aicode-provider-keys:"))
        val envelope = json.parseToJsonElement(encoded.removePrefix("aicode-provider-keys:")).jsonObject
        assertEquals(setOf("version", "keys"), envelope.keys)
        assertEquals(JsonPrimitive(1), envelope["version"])
        val storedKeys = envelope.getValue("keys") as JsonArray
        assertEquals(2, storedKeys.size)
        storedKeys.zip(keys).forEach { (wire, key) ->
            assertEquals(setOf("value", "weight", "baseUrl"), wire.jsonObject.keys)
            assertEquals(JsonPrimitive(key.value), wire.jsonObject["value"])
            assertEquals(JsonPrimitive(key.weight), wire.jsonObject["weight"])
            assertEquals(JsonPrimitive(key.baseUrl), wire.jsonObject["baseUrl"])
        }
        assertEquals(keys, decodeProviderKeys(encoded))
        assertNotEquals(keys[0].id, keys[1].id)
        assertEquals(keys[0].id, keys[0].copy(weight = 99, baseUrl = "  ${keys[0].baseUrl}  ").id)
    }

    @Test
    fun gsonEditorRoundTripDoesNotPersistComputedIdOrMergeSameTokenAddresses() {
        val gson = Gson()
        val encoded = gson.toJson(config)
        val array = JsonParser.parseString(encoded).asJsonObject.getAsJsonArray("apiKeys")
        assertEquals(2, array.size())
        array.forEach {
            assertEquals(setOf("value", "weight", "baseUrl"), it.asJsonObject.keySet())
            assertFalse(it.asJsonObject.has("id"))
        }
        val decoded = gson.fromJson(encoded, AIProviderConfig::class.java).sanitized()
        assertEquals(config, decoded)
        assertEquals(keys.map { it.id }, decoded.apiKeys.map { it.id })
        assertEquals(keys.map { it.baseUrl }, decoded.apiKeys.map { decoded.effectiveBaseUrl(it) })
    }

    @Test
    fun repositoryExportAndRestoreKeepBothSameTokenEntriesWeightsAddressesAndOrder() = runBlocking {
        val source = fixture("source")
        val destination = fixture("destination")
        source.repository.saveProvider(config)
        val saved = source.repository.getProviderById(config.id)!!
        assertEquals(keys, saved.apiKeys)
        val row = source.database.aiProviderDao().getProviderById(config.id)!!
        val stored = KeystoreCipher.decryptString(row.apiKeys)
        assertEquals(keys, decodeProviderKeys(stored))
        val options = BackupOptions(
            providers = true, remoteConnections = false, chatHistory = false,
            mcpServers = false, permissionRules = false, appSettings = false
        )
        val archive = ByteArrayOutputStream().also { source.manager.export(null, options, it) }.toByteArray()
        val metadata = TarArchiveInputStream(GzipCompressorInputStream(ByteArrayInputStream(archive))).use { tar ->
            assertEquals("metadata.json", tar.nextEntry?.name)
            json.decodeFromString<BackupMetadata>(tar.readBytes().toString(Charsets.UTF_8))
        }
        assertEquals(stored, metadata.providers.single().apiKeys)
        assertEquals(RestoreStats(providers = 1), destination.manager.import(
            ByteArrayInputStream(archive), null, selectedWorkspaces = emptySet(), selectedPluginIds = emptySet()
        ).getOrThrow())
        val restored = destination.repository.getProviderById(config.id)!!
        assertEquals(saved, restored)
        assertEquals(keys, restored.apiKeys)
        assertEquals(keys.map { it.id }, restored.apiKeys.map { it.id })
        assertEquals(keys.map { it.baseUrl }, restored.apiKeys.map { restored.effectiveBaseUrl(it) })
        assertEquals(stored, KeystoreCipher.decryptString(destination.database.aiProviderDao().getProviderById(config.id)!!.apiKeys))
    }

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
