package com.aicode.feature.settings.data.repository

import android.app.Application
import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class GeneralSettingsSftpLimitTest {
    private lateinit var context: Context
    private lateinit var store: DataStore<Preferences>

    @Before
    @Suppress("UNCHECKED_CAST")
    fun setUp() = runBlocking {
        context = RuntimeEnvironment.getApplication()
        val getter = Class.forName("com.aicode.feature.settings.data.repository.GeneralSettingsRepositoryKt")
            .getDeclaredMethod("getGeneralDataStore", Context::class.java)
        getter.isAccessible = true
        store = getter.invoke(null, context) as DataStore<Preferences>
        store.edit { it.clear() }
        Unit
    }

    @Test
    fun streamRecoveryRequiresOptInAndDoesNotResetOtherNetworkPreferences() = runBlocking {
        val repository = GeneralSettingsRepository(context)
        assertEquals(StreamRecoverySettings(false, 3, true, true, true), repository.streamRecoveryFlow.first())
        repository.setMaxNetworkRetries(0)
        repository.updateStreamRecovery { it.copy(enabled = true, limit = 0) }
        assertEquals(1, repository.streamRecoveryFlow.first().limit)
        repository.updateStreamRecovery { it.copy(waitForNetwork = false, checkProxy = false, showStatus = false, limit = 8) }
        assertEquals(StreamRecoverySettings(true, 3, false, false, false), GeneralSettingsRepository(context).streamRecoveryFlow.first())
        assertEquals(0, repository.maxNetworkRetries())
    }

    @Test
    fun existingMainOptInDoesNotAuthorizeChildrenAndBothCanBeChangedIndependently() = runBlocking {
        store.edit { it[androidx.datastore.preferences.core.booleanPreferencesKey("stream_recovery")] = true }
        val repository = GeneralSettingsRepository(context)
        assertEquals(StreamRecoverySettings(enabled = true), repository.streamRecoveryFlow.first())
        repository.updateStreamRecovery { it.copy(subagentsEnabled = true, limit = 2) }
        repository.updateStreamRecovery { it.copy(enabled = false) }
        assertEquals(StreamRecoverySettings(subagentsEnabled = true, limit = 2),
            GeneralSettingsRepository(context).streamRecoveryFlow.first())
    }

    @Test
    fun defaultAndValidLimitsSurviveRepositoryRecreation() = runBlocking {
        assertEquals(3, GeneralSettingsRepository(context).sftpChannelLimitFlow.first())
        val repository = GeneralSettingsRepository(context)
        for (limit in listOf(1, 3, 20)) {
            repository.setSftpChannelLimit(limit)
            assertEquals(limit, store.data.first()[intPreferencesKey("sftp_channel_limit")])
            assertEquals(limit, GeneralSettingsRepository(context).sftpChannelLimitFlow.first())
        }
    }

    @Test
    fun storedAndSubmittedOutOfRangeLimitsAreClampedWithoutChangingOtherPreferences() = runBlocking {
        val repository = GeneralSettingsRepository(context)
        repository.setEnterToSend(true)
        repository.setMaxNetworkRetries(4)
        for ((submitted, expected) in listOf(-10 to 1, 0 to 1, 21 to 20, Int.MAX_VALUE to 20)) {
            repository.setSftpChannelLimit(submitted)
            assertEquals(expected, store.data.first()[intPreferencesKey("sftp_channel_limit")])
            assertEquals(expected, repository.sftpChannelLimitFlow.first())
            store.edit { it[intPreferencesKey("sftp_channel_limit")] = submitted }
            assertEquals(expected, GeneralSettingsRepository(context).sftpChannelLimitFlow.first())
        }
        assertEquals(true, repository.enterToSendFlow.first())
        assertEquals(4, repository.maxNetworkRetries())
    }
}
