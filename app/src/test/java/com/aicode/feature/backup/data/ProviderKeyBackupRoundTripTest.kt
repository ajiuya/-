package com.aicode.feature.backup.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.aicode.core.security.KeystoreCipher
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.agent.domain.mcp.McpManager
import com.aicode.feature.agent.domain.permission.PermissionRulesRepository
import com.aicode.feature.agent.domain.recovery.RecoveryRepository
import com.aicode.feature.backup.domain.BackupMetadata
import com.aicode.feature.backup.domain.BackupOptions
import com.aicode.feature.backup.domain.BackupSnapshot
import com.aicode.feature.backup.domain.ProviderDto
import com.aicode.feature.backup.domain.RestoreStats
import com.aicode.feature.backup.domain.toMetadata
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.plugin.runtime.PluginBackupArchiveService
import com.aicode.feature.settings.data.local.entity.AIProviderEntity
import com.aicode.feature.settings.data.repository.AIProviderRepositoryImpl
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.KeyRotationStrategy
import com.aicode.feature.settings.domain.model.ProviderKey
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import io.mockk.Called
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Provider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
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
class ProviderKeyBackupRoundTripTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val databases = mutableListOf<AgentDatabase>()
    private val encryptionSequence = AtomicLong()
    private lateinit var deviceKey: SecretKey
    private lateinit var source: Fixture
    private lateinit var destination: Fixture
    private val providersOnly = BackupOptions(
        providers = true, remoteConnections = false, chatHistory = false,
        mcpServers = false, permissionRules = false, appSettings = false
    )

    @Before
    fun setUp() {
        useDeviceKey(0x17)
        mockkObject(KeystoreCipher)
        every { KeystoreCipher.encryptBytes(any()) } answers {
            val iv = ByteBuffer.allocate(12).putInt(17).putLong(encryptionSequence.incrementAndGet()).array()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, deviceKey, GCMParameterSpec(128, iv))
            iv + cipher.doFinal(firstArg<ByteArray>())
        }
        every { KeystoreCipher.decryptBytes(any()) } answers {
            val bytes = firstArg<ByteArray>()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, deviceKey, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            cipher.doFinal(bytes.copyOfRange(12, bytes.size))
        }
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
    fun streamedExportRestoresEveryKeyWeightAddressAndBothOrdersWithDestinationEncryption() = runBlocking<Unit> {
        val original = saveNewProviders()
        val sourceRows = source.database.aiProviderDao().getAllProvidersOnce()
        val sourceRaw = sourceRows.associate { it.id to KeystoreCipher.decryptString(it.apiKeys) }
        sourceRows.forEach { assertEncryptedText(sourceRaw.getValue(it.id), it.apiKeys) }
        val archive = export(source)
        val metadata = exportedMetadata(archive)

        assertEquals(listOf("provider-b", "provider-a"), metadata.providers.map { it.id })
        metadata.providers.forEach { dto ->
            assertTrue("Export must preserve the provider key TEXT verbatim", dto.apiKeys == sourceRaw.getValue(dto.id))
            val expected = original.single { it.id == dto.id }
            assertTrue("Export must decrypt the single-key field", dto.apiKey == expected.apiKey)
            assertTrue("New saves must use the versioned TEXT prefix", dto.apiKeys!!.startsWith("aicode-provider-keys:"))
        }
        assertFalse(metadata.includesAppSettings)
        assertTrue(metadata.globalPermissionRules.isEmpty())
        assertTrue(metadata.contentSections.isEmpty())

        useDeviceKey(0x71)
        val stats = restore(destination, archive)

        assertEquals(RestoreStats(providers = 2), stats)
        assertProviderLists(original, destination.repository.getAllProviders().first())
        assertRestoredRows(sourceRows, sourceRaw)
        assertExportedRawKeys(destination, sourceRaw)
        assertIsolated()
    }

    @Test
    fun exportedKeysSurviveBackupSnapshotSerializationAndLegacySnapshotRestore() = runBlocking<Unit> {
        val original = saveNewProviders()
        val sourceRows = source.database.aiProviderDao().getAllProvidersOnce()
        val sourceRaw = sourceRows.associate { it.id to KeystoreCipher.decryptString(it.apiKeys) }
        sourceRows.forEach { assertEncryptedText(sourceRaw.getValue(it.id), it.apiKeys) }
        val metadata = exportedMetadata(export(source))
        val snapshot = BackupSnapshot(
            schemaVersion = metadata.schemaVersion, appVersion = metadata.appVersion,
            createdAt = metadata.createdAt, providers = metadata.providers
        )
        val serialized = json.encodeToString(BackupSnapshot.serializer(), snapshot)
        val decoded = json.decodeFromString<BackupSnapshot>(serialized)
        assertTrue("Snapshot serialization must preserve every provider field", snapshot == decoded)
        assertTrue("Snapshot metadata must retain the opaque key TEXT", metadata.providers == decoded.toMetadata().providers)

        useDeviceKey(0x71)
        val stats = restore(destination, tarGz("snapshot.json", serialized))

        assertEquals(RestoreStats(providers = 2), stats)
        assertProviderLists(original, destination.repository.getAllProviders().first())
        assertRestoredRows(sourceRows, sourceRaw)
        assertExportedRawKeys(destination, sourceRaw)
        assertIsolated()
    }

    @Test
    fun legacyBareKeysRemainUsableThroughStreamedAndSnapshotArchives() = runBlocking<Unit> {
        assertLegacyRawRoundTrip(
            "\n  synthetic-backup-bare-first  \n\nsynthetic-backup-bare-second\n",
            listOf(ProviderKey("synthetic-backup-bare-first"), ProviderKey("synthetic-backup-bare-second"))
        )
    }

    @Test
    fun legacyWeightedKeysKeepLastSeparatorRulesAndOriginalTextAcrossBothArchives() = runBlocking<Unit> {
        val raw = """
            synthetic-backup-weighted|7
            synthetic-backup|embedded|separator|9
            synthetic-backup-default|not-a-number
            synthetic-backup-disabled|0
            synthetic-backup-negative|-5
            synthetic-backup-capped|1000001
            synthetic-backup-overflow|2147483648
            |4
        """.trimIndent()
        assertLegacyRawRoundTrip(raw, listOf(
            ProviderKey("synthetic-backup-weighted", 7),
            ProviderKey("synthetic-backup|embedded|separator", 9),
            ProviderKey("synthetic-backup-default", 1),
            ProviderKey("synthetic-backup-disabled", 0),
            ProviderKey("synthetic-backup-negative", 0),
            ProviderKey("synthetic-backup-capped", 1000000),
            ProviderKey("synthetic-backup-overflow", 1)
        ))
    }

    @Test
    fun missingAndNullMultiKeyFieldsKeepExistingSingleKeyDefaultsInBothArchives() = runBlocking<Unit> {
        for (name in listOf("metadata.json", "snapshot.json")) {
            for (fields in listOf("", """, "multiKeyEnabled":null, "apiKeys":null, "sortOrder":null,
                "keyRotationStrategy":null, "keyFailoverThreshold":null, "keyCooldownMinutes":null, "keySwitchStatusCodes":null""")) {
                val serialized = legacyDocument(fields)
                val dto = decodedProvider(name, serialized)
                assertTrue("An absent legacy key list must remain null in the DTO", dto.apiKeys == null)
                assertNull(dto.multiKeyEnabled)
                assertNull(dto.sortOrder)

                assertEquals(RestoreStats(providers = 1), restore(destination, tarGz(name, serialized)))

                val row = destination.database.aiProviderDao().getProviderById("legacy-provider")!!
                assertFalse(row.multiKeyEnabled)
                assertTrue("An absent legacy key list must remain empty at rest", row.apiKeys.isEmpty())
                assertEquals(0, row.sortOrder)
                assertEquals("SEQUENTIAL", row.keyRotationStrategy)
                assertEquals(2, row.keyFailoverThreshold)
                assertEquals(5, row.keyCooldownMinutes)
                assertEquals("", row.keySwitchStatusCodes)
                val restored = destination.repository.getProviderById(row.id)!!
                assertTrue(restored.apiKeys.isEmpty())
                assertTrue("The legacy single key must remain usable", restored.firstUsableApiKey == "synthetic-backup-single")
                assertEquals("https://provider.example.invalid/base", restored.effectiveBaseUrl())
            }
        }
        assertIsolated()
    }

    @Test
    fun explicitlyEnabledMultiKeyModeWithMissingOrNullKeysRetainsSingleKeyFallback() = runBlocking<Unit> {
        for (name in listOf("metadata.json", "snapshot.json")) {
            for (fields in listOf(""", "multiKeyEnabled":true""", """, "multiKeyEnabled":true, "apiKeys":null""")) {
                val serialized = legacyDocument(fields)
                assertTrue("An absent legacy key list must remain null in the DTO", decodedProvider(name, serialized).apiKeys == null)

                assertEquals(RestoreStats(providers = 1), restore(destination, tarGz(name, serialized)))

                val row = destination.database.aiProviderDao().getProviderById("legacy-provider")!!
                assertTrue(row.multiKeyEnabled)
                assertTrue("An absent legacy key list must remain empty at rest", row.apiKeys.isEmpty())
                val restored = destination.repository.getProviderById(row.id)!!
                assertTrue(restored.apiKeys.isEmpty())
                assertTrue("An absent list must preserve the single-key fallback", restored.firstUsableApiKey == "synthetic-backup-single")
                assertEquals("https://provider.example.invalid/base", restored.effectiveBaseUrl())
            }
        }
        assertIsolated()
    }

    @Test
    fun versionOneEmptyKeyArrayRemainsDistinctFromAnAbsentLegacyField() = runBlocking<Unit> {
        val raw = "aicode-provider-keys:{\"version\":1,\"keys\":[]}"
        for (name in listOf("metadata.json", "snapshot.json")) {
            val serialized = documentWithRawKeys(raw)
            assertTrue("An explicit empty array must remain a non-null TEXT value", decodedProvider(name, serialized).apiKeys == raw)

            assertEquals(RestoreStats(providers = 1), restore(destination, tarGz(name, serialized)))

            val row = destination.database.aiProviderDao().getProviderById("legacy-provider")!!
            assertEncryptedText(raw, row.apiKeys)
            val restored = destination.repository.getProviderById(row.id)!!
            assertTrue(restored.apiKeys.isEmpty())
            assertTrue("An empty list must preserve the single-key fallback", restored.firstUsableApiKey == "synthetic-backup-single")
            assertExportedRawKeys(destination, mapOf(row.id to raw))
        }
        assertIsolated()
    }

    @Test
    fun versionOneKeysMissingWeightAndAddressUseDefaultsAfterRealRestore() = runBlocking<Unit> {
        val raw = """aicode-provider-keys:{"version":1,"keys":[{"value":"synthetic-backup-default-fields"}]}"""
        for (name in listOf("metadata.json", "snapshot.json")) {
            assertEquals(RestoreStats(providers = 1), restore(destination, tarGz(name, documentWithRawKeys(raw))))

            val row = destination.database.aiProviderDao().getProviderById("legacy-provider")!!
            assertEncryptedText(raw, row.apiKeys)
            val restored = destination.repository.getProviderById(row.id)!!
            assertTrue("Missing key fields must keep their declared defaults", restored.apiKeys == listOf(ProviderKey("synthetic-backup-default-fields")))
            assertEquals("https://provider.example.invalid/base", restored.effectiveBaseUrl())
            assertExportedRawKeys(destination, mapOf(row.id to raw))
        }
        assertIsolated()
    }

    @Test
    fun unknownKeyStorageVersionsRemainOpaqueInBackupsAndRepositoryRejectsThem() = runBlocking<Unit> {
        for (version in listOf(0, 2, 2147483647)) {
            assertInvalidRawRoundTrip("""aicode-provider-keys:{"version":$version,"keys":[{"value":"synthetic-backup-invalid"}]}""")
        }
        assertIsolated()
    }

    @Test
    fun malformedVersionedKeysAreNeverSilentlyRestoredAsAnEmptyRepositoryList() = runBlocking<Unit> {
        for (raw in listOf(
            "aicode-provider-keys:{",
            """aicode-provider-keys:{"version":1,"keys":"synthetic-backup-invalid"}""",
            """aicode-provider-keys:{"version":1,"keys":[{"value":"synthetic-backup-invalid","weight":{}}]}"""
        )) {
            assertInvalidRawRoundTrip(raw)
        }
        assertIsolated()
    }

    private suspend fun saveNewProviders(): List<AIProviderConfig> {
        val first = AIProviderConfig(
            id = "provider-a", name = "Synthetic provider A", type = ProviderType.OPENAI,
            apiKey = "synthetic-backup-single-a", multiKeyEnabled = true,
            apiKeys = listOf(
                ProviderKey("synthetic-backup-z|pipe", 7, "https://key-z.example.invalid/custom/v1"),
                ProviderKey("synthetic-backup-a", 1),
                ProviderKey("synthetic-backup-quoted-\"-\\", 0, "http://127.0.0.1:18017/full?mode=test&n=1"),
                ProviderKey("synthetic-backup-max", 1000000, "https://key-max.example.invalid:8443/a%2Fb")
            ),
            keyRotationStrategy = KeyRotationStrategy.ROUND_ROBIN,
            keyFailoverThreshold = 4, keyCooldownMinutes = 11, keySwitchStatusCodes = listOf(429, 503),
            baseUrl = "https://provider-a.example.invalid/fallback", defaultModel = "model-a",
            models = listOf("model-a", "model-b"), selectedModel = "model-b", useFullUrl = true
        )
        val second = AIProviderConfig(
            id = "provider-b", name = "Synthetic provider B", type = ProviderType.ANTHROPIC,
            apiKey = "synthetic-backup-single-b", multiKeyEnabled = false,
            apiKeys = listOf(ProviderKey("synthetic-backup-stored-while-disabled", 3, "https://inactive.example.invalid/v1")),
            baseUrl = "https://provider-b.example.invalid/fallback", defaultModel = "model-c",
            models = listOf("model-c"), anthropicCacheBreakpoints = false
        )
        source.repository.saveProvider(first)
        source.repository.saveProvider(second)
        source.repository.reorderProviders(listOf(second, first))
        val expected = listOf(second.copy(sortOrder = 0), first.copy(sortOrder = 1))
        assertProviderLists(expected, source.repository.getAllProviders().first())
        return expected
    }

    private suspend fun assertLegacyRawRoundTrip(raw: String, expectedKeys: List<ProviderKey>) {
        source.database.aiProviderDao().insertProvider(AIProviderEntity(
            id = "legacy-provider", name = "Synthetic legacy provider", type = "OPENAI",
            apiKey = KeystoreCipher.encryptString("synthetic-backup-single"), multiKeyEnabled = true,
            apiKeys = KeystoreCipher.encryptString(raw), baseUrl = "https://provider.example.invalid/base",
            defaultModel = "model-legacy", sortOrder = 6
        ))
        val expected = source.repository.getProviderById("legacy-provider")!!
        assertTrue("Legacy key parsing must retain the historical values, weights and order", expected.apiKeys == expectedKeys)
        val sourceRows = source.database.aiProviderDao().getAllProvidersOnce()
        val streamed = export(source)
        val metadata = exportedMetadata(streamed)
        assertTrue("Legacy TEXT must be exported without normalization", metadata.providers.single().apiKeys == raw)
        val snapshot = BackupSnapshot(schemaVersion = metadata.schemaVersion, createdAt = metadata.createdAt, providers = metadata.providers)
        val legacy = tarGz("snapshot.json", json.encodeToString(BackupSnapshot.serializer(), snapshot))

        useDeviceKey(0x71)
        for (archive in listOf(streamed, legacy)) {
            assertEquals(RestoreStats(providers = 1), restore(destination, archive))
            assertProviderLists(listOf(expected), destination.repository.getAllProviders().first())
            assertRestoredRows(sourceRows, mapOf(expected.id to raw))
            assertExportedRawKeys(destination, mapOf(expected.id to raw))
        }
        assertIsolated()
    }

    private suspend fun assertInvalidRawRoundTrip(raw: String) {
        for (name in listOf("metadata.json", "snapshot.json")) {
            val serialized = documentWithRawKeys(raw)
            assertTrue("Backups must preserve unsupported key TEXT for explicit validation on read", decodedProvider(name, serialized).apiKeys == raw)
            assertEquals(RestoreStats(providers = 1), restore(destination, tarGz(name, serialized)))
            val row = destination.database.aiProviderDao().getProviderById("legacy-provider")!!
            assertEncryptedText(raw, row.apiKeys)
            val result = runCatching { destination.repository.getProviderById(row.id) }
            assertTrue("Invalid key TEXT must fail instead of producing an empty key list", result.exceptionOrNull() is IllegalArgumentException)
            assertFalse("Validation errors must not echo key contents", result.exceptionOrNull()?.message.orEmpty().contains("synthetic-backup-invalid"))
            assertExportedRawKeys(destination, mapOf(row.id to raw))
        }
    }

    private suspend fun assertRestoredRows(before: List<AIProviderEntity>, raw: Map<String, String>) {
        val after = destination.database.aiProviderDao().getAllProvidersOnce()
        assertEquals(before.map { it.id }, after.map { it.id })
        before.zip(after).forEach { (sourceRow, destinationRow) ->
            assertTrue("Restore must encrypt the key TEXT again for the destination device", sourceRow.apiKeys != destinationRow.apiKeys)
            assertTrue("Restore must encrypt the single key again for the destination device", sourceRow.apiKey != destinationRow.apiKey)
            assertEncryptedText(raw.getValue(sourceRow.id), destinationRow.apiKeys)
            assertTrue("Restored single key must be encrypted at rest", KeystoreCipher.isEncryptedString(destinationRow.apiKey))
            assertTrue("Restore must preserve all other provider columns", sourceRow.copy(apiKey = destinationRow.apiKey, apiKeys = destinationRow.apiKeys) == destinationRow)
        }
    }

    private fun assertProviderLists(expected: List<AIProviderConfig>, actual: List<AIProviderConfig>) {
        assertEquals(expected.map { it.id }, actual.map { it.id })
        expected.zip(actual).forEach { (before, after) ->
            assertTrue("Repository provider configuration changed during backup restore", before == after)
            assertEquals(before.effectiveBaseUrl(), after.effectiveBaseUrl())
            before.apiKeys.forEach { key ->
                val expectedUrl = if (before.multiKeyEnabled) key.baseUrl.ifBlank { before.baseUrl } else before.baseUrl
                assertEquals(expectedUrl, after.effectiveBaseUrl(key.value))
            }
            assertEquals(before.baseUrl, after.effectiveBaseUrl("synthetic-backup-unknown-key"))
        }
    }

    private fun assertEncryptedText(expected: String, actual: String) {
        assertTrue("Provider key TEXT must be encrypted at rest", KeystoreCipher.isEncryptedString(actual))
        assertTrue("Provider key TEXT must not be stored in plaintext", expected != actual)
        assertTrue("The decrypted provider key TEXT changed", expected == KeystoreCipher.decryptString(actual))
    }

    private suspend fun assertExportedRawKeys(fixture: Fixture, expected: Map<String, String>) {
        val providers = exportedMetadata(export(fixture)).providers
        assertEquals(expected.keys, providers.map { it.id }.toSet())
        providers.forEach { dto ->
            assertTrue("Re-export must preserve the original key TEXT without parsing or re-encoding", expected.getValue(dto.id) == dto.apiKeys)
        }
    }

    private fun legacyDocument(fields: String) = """{
        "schemaVersion":71,"createdAt":1,"providers":[{
            "id":"legacy-provider","name":"Synthetic legacy provider","type":"OPENAI",
            "apiKey":"synthetic-backup-single","baseUrl":"https://provider.example.invalid/base",
            "defaultModel":"model-legacy"$fields
        }]
    }""".trimIndent()

    private fun documentWithRawKeys(raw: String): String {
        val document = json.parseToJsonElement(legacyDocument("")).jsonObject
        val provider = (document.getValue("providers") as JsonArray).single().jsonObject
        return JsonObject(document + ("providers" to JsonArray(listOf(JsonObject(provider + mapOf(
            "multiKeyEnabled" to JsonPrimitive(true), "apiKeys" to JsonPrimitive(raw)
        )))))).toString()
    }

    private fun decodedProvider(name: String, serialized: String): ProviderDto = if (name == "metadata.json") {
        json.decodeFromString<BackupMetadata>(serialized).providers.single()
    } else {
        json.decodeFromString<BackupSnapshot>(serialized).providers.single()
    }

    private suspend fun export(fixture: Fixture): ByteArray = ByteArrayOutputStream().also {
        fixture.manager.export(null, providersOnly, it)
    }.toByteArray()

    private suspend fun restore(fixture: Fixture, archive: ByteArray): RestoreStats = fixture.manager.import(
        ByteArrayInputStream(archive), null, selectedWorkspaces = emptySet(), selectedPluginIds = emptySet()
    ).getOrThrow()

    private fun exportedMetadata(bytes: ByteArray): BackupMetadata {
        TarArchiveInputStream(GzipCompressorInputStream(ByteArrayInputStream(bytes))).use { tar ->
            val entry = tar.nextEntry
            assertEquals("metadata.json", entry?.name)
            val result = json.decodeFromString<BackupMetadata>(String(tar.readBytes(), Charsets.UTF_8))
            assertNull(tar.nextEntry)
            assertEquals(AgentDatabase.SCHEMA_VERSION, result.schemaVersion)
            return result
        }
    }

    private fun tarGz(name: String, serialized: String): ByteArray {
        val output = ByteArrayOutputStream()
        val payload = serialized.toByteArray(Charsets.UTF_8)
        TarArchiveOutputStream(GzipCompressorOutputStream(output)).use { tar ->
            tar.putArchiveEntry(TarArchiveEntry(name).apply { size = payload.size.toLong() })
            tar.write(payload)
            tar.closeArchiveEntry()
        }
        return output.toByteArray()
    }

    private fun useDeviceKey(seed: Int) {
        deviceKey = SecretKeySpec(ByteArray(16) { seed.toByte() }, "AES")
    }

    private fun fixture(name: String): Fixture {
        val context = mockk<Context>(relaxed = true)
        val cache = temporary.newFolder("$name-cache")
        every { context.cacheDir } returns cache
        every { context.filesDir } returns temporary.newFolder("$name-files")
        val database = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(), AgentDatabase::class.java
        ).allowMainThreadQueries().build().also { databases += it }
        val plugins = mockk<PluginManager>()
        every { plugins.snapshot } returns MutableStateFlow(PluginSnapshot())
        val repository = AIProviderRepositoryImpl(database.aiProviderDao(), database, Provider { plugins })
        val files = mockk<BackupFileContentService>()
        val fullPlugins = mockk<PluginFullBackupService>()
        val mcp = mockk<McpManager>()
        val permissions = mockk<PermissionRulesRepository>()
        val workspaces = mockk<WorkspaceRepository>()
        val recovery = mockk<RecoveryRepository>()
        val archives = PluginBackupArchiveService(plugins, mockk(), Provider { mockk() }, mockk())
        val manager = BackupManagerImpl(
            context = context, aiProviderDao = database.aiProviderDao(), remoteConnectionDao = database.remoteConnectionDao(),
            chatSessionDao = database.chatSessionDao(), agentMessageDao = database.agentMessageDao(), todoItemDao = database.todoItemDao(),
            mcpConfigRepository = mockk(), mcpManager = mcp, permissionRulesRepository = permissions,
            themeSettingsRepository = mockk(), keepaliveSettingsRepository = mockk(), liveNotificationSettingsRepository = mockk(),
            approvalNotificationSettingsRepository = mockk(), screenOnSettingsRepository = mockk(), agentSoundSettingsRepository = mockk(),
            generalSettingsRepository = mockk(), logSettingsRepository = mockk(), visionModelSettingsRepository = mockk(),
            compactionModelSettingsRepository = mockk(), syncSettingsRepository = mockk(), workspaceRepository = workspaces,
            backgroundSettingsRepository = mockk(), chatBubbleSettingsRepository = mockk(), subAgentInteractionDao = database.subAgentInteractionDao(),
            projectMemoryJournal = mockk(), recoveryRepository = recovery, agentDatabase = database,
            pluginArchives = archives, backupContent = BackupContentService(context, files, fullPlugins)
        )
        return Fixture(database, repository, manager, cache, files, fullPlugins, mcp, permissions, workspaces, recovery)
    }

    private fun assertIsolated() {
        for (fixture in listOf(source, destination)) {
            assertEquals(emptyList<String>(), fixture.cache.list()!!.toList())
            verify { fixture.files wasNot Called }
            verify { fixture.fullPlugins wasNot Called }
            verify { fixture.mcp wasNot Called }
            verify { fixture.permissions wasNot Called }
            verify { fixture.workspaces wasNot Called }
            verify { fixture.recovery wasNot Called }
        }
    }

    private data class Fixture(
        val database: AgentDatabase,
        val repository: AIProviderRepositoryImpl,
        val manager: BackupManagerImpl,
        val cache: File,
        val files: BackupFileContentService,
        val fullPlugins: PluginFullBackupService,
        val mcp: McpManager,
        val permissions: PermissionRulesRepository,
        val workspaces: WorkspaceRepository,
        val recovery: RecoveryRepository
    )
}
