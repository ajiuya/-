package com.aicode.feature.settings.data.repository

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.aicode.core.security.KeystoreCipher
import com.aicode.feature.agent.data.local.database.AgentDatabase
import com.aicode.feature.plugin.domain.PluginManager
import com.aicode.feature.plugin.domain.PluginSnapshot
import com.aicode.feature.settings.data.local.entity.AIProviderEntity
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.model.sanitized
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import javax.inject.Provider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class ProviderWebSocketConfigTest {
    private lateinit var database: AgentDatabase
    private lateinit var repository: AIProviderRepositoryImpl

    @Before
    fun setUp() {
        mockkObject(KeystoreCipher)
        every { KeystoreCipher.encryptString(any()) } answers { firstArg<String>() }
        every { KeystoreCipher.decryptString(any()) } answers { firstArg<String>() }
        database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), AgentDatabase::class.java
        ).allowMainThreadQueries().build()
        val plugins = mockk<PluginManager> { every { snapshot } returns MutableStateFlow(PluginSnapshot()) }
        repository = AIProviderRepositoryImpl(database.aiProviderDao(), database, Provider { plugins })
    }

    @After
    fun tearDown() {
        try {
            if (::database.isInitialized) database.close()
        } finally {
            unmockkObject(KeystoreCipher)
        }
    }

    @Test
    fun configAndEntityDefaultToDisabledAndSanitizationPreservesBothFlags() {
        assertFalse(provider().useResponseWebSocket)
        assertFalse(entity().useResponseWebSocket)
        for (responseApi in listOf(false, true)) {
            for (webSocket in listOf(false, true)) {
                val config = provider().copy(useResponseApi = responseApi, useResponseWebSocket = webSocket)
                assertEquals(config, config.sanitized())
            }
        }
    }

    @Test
    fun repositorySavesAndReloadsBothFlagsIndependentlyForEveryProviderType() = runBlocking {
        for (type in ProviderType.entries) {
            for (responseApi in listOf(false, true)) {
                for (webSocket in listOf(false, true)) {
                    val config = provider().copy(type = type, useResponseApi = responseApi, useResponseWebSocket = webSocket)
                    repository.saveProvider(config)
                    assertEquals(entity().copy(type = type.name, useResponseApi = responseApi, useResponseWebSocket = webSocket,
                        apiKeys = """aicode-provider-keys:{"version":1,"keys":[]}"""),
                        database.aiProviderDao().getProviderById(config.id))
                    val expected = config.copy(sortOrder = 0)
                    assertEquals(expected, repository.getProviderById(config.id))
                    assertEquals(listOf(expected), repository.getAllProviders().first())
                }
            }
        }
    }

    @Test
    fun repositoryReadsDirectEntityRowsWithoutChangingEitherFlagOrAnyStoredValue() = runBlocking {
        for (responseApi in listOf(false, true)) {
            for (webSocket in listOf(false, true)) {
                val row = entity().copy(useResponseApi = responseApi, useResponseWebSocket = webSocket)
                database.aiProviderDao().insertProvider(row)
                val expected = provider().copy(sortOrder = 0, useResponseApi = responseApi, useResponseWebSocket = webSocket)
                assertEquals(expected, repository.getProviderById(row.id))
                assertEquals(listOf(expected), repository.getAllProviders().first())
                assertEquals(row, database.aiProviderDao().getProviderById(row.id))
            }
        }
    }

    private fun provider() = AIProviderConfig(
        id = "provider", name = "Fixture", type = ProviderType.OPENAI, apiKey = "fixture-key",
        baseUrl = "https://fixture.test/v1", defaultModel = "model", selectedModel = "model"
    )

    private fun entity() = AIProviderEntity(
        id = "provider", name = "Fixture", type = "OPENAI", apiKey = "fixture-key",
        baseUrl = "https://fixture.test/v1", defaultModel = "model", selectedModel = "model"
    )
}
