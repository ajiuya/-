package com.aicode.feature.starprompt.data

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
class StarPromptRepositoryTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private fun TestScope.dataStore() = File(temporaryFolder.newFolder(), "star.preferences_pb").let { file ->
        PreferenceDataStoreFactory.create(scope = backgroundScope, produceFile = { file })
    }

    @Test
    fun `snooze state survives closing and reopening its disk DataStore`() = runTest {
        val file = File(temporaryFolder.root, "reopen.preferences_pb")
        val owner = SupervisorJob()
        val dataStore = PreferenceDataStoreFactory.create(
            scope = CoroutineScope(owner + StandardTestDispatcher(testScheduler)),
            produceFile = { file }
        )
        val repository = StarPromptRepository(dataStore)
        repository.addForegroundDuration(123)
        repository.markSnoozed(1_700_000_000_000L)
        val expected = repository.recordFlow.first()
        owner.cancelAndJoin()
        val reopened = PreferenceDataStoreFactory.create(scope = backgroundScope, produceFile = { file })
        assertEquals(expected, StarPromptRepository(reopened).recordFlow.first())
    }

    @Test
    fun `foreground progress is positive capped overflow safe and retained by new repository`() = runTest {
        val dataStore = dataStore()
        val repository = StarPromptRepository(dataStore)
        repository.addForegroundDuration(-1)
        repository.addForegroundDuration(0)
        assertEquals(StarPromptRecord(), repository.recordFlow.first())
        repository.addForegroundDuration(42_345)
        assertEquals(42_345L, StarPromptRepository(dataStore).recordFlow.first().accumulatedForegroundMs)
        repository.addForegroundDuration(Long.MAX_VALUE)
        assertEquals(
            StarPromptRepository.TRIGGER_FOREGROUND_MS,
            repository.recordFlow.first().accumulatedForegroundMs
        )
        repository.addForegroundDuration(Long.MAX_VALUE)
        assertEquals(
            StarPromptRepository.TRIGGER_FOREGROUND_MS,
            repository.recordFlow.first().accumulatedForegroundMs
        )
    }

    @Test
    fun `snooze writes 3 7 14 days and continues 14 days indefinitely`() = runTest {
        val dataStore = dataStore()
        var repository = StarPromptRepository(dataStore)
        repository.addForegroundDuration(123)
        var now = 1_700_000_000_000L
        listOf(3L, 7L, 14L, 14L, 14L, 14L).forEachIndexed { index, days ->
            repository.markSnoozed(now)
            repository = StarPromptRepository(dataStore)
            val record = repository.recordFlow.first()
            assertEquals(StarPromptStatus.SNOOZED, record.status)
            assertEquals(index + 1, record.snoozeCount)
            assertEquals(now + days * StarPromptRepository.DAY_MS, record.nextPromptAtMs)
            repository.addForegroundDuration(1_000)
            assertEquals(123L, repository.recordFlow.first().accumulatedForegroundMs)
            now = record.nextPromptAtMs
        }
    }

    @Test
    fun `star and dismiss persist quiet and ignore further snooze or foreground writes`() = runTest {
        for (star in listOf(true, false)) {
            val dataStore = dataStore()
            val repository = StarPromptRepository(dataStore)
            repository.addForegroundDuration(123)
            if (star) repository.markStarred() else repository.markDismissed()
            val quiet = repository.recordFlow.first()
            assertEquals(if (star) StarPromptStatus.STARRED else StarPromptStatus.DISMISSED, quiet.status)
            repository.markSnoozed(1_700_000_000_000L)
            repository.addForegroundDuration(1_000)
            assertEquals(quiet, StarPromptRepository(dataStore).recordFlow.first())
        }
    }

    @Test
    fun `invalid persisted values are normalized without changing stored keys`() = runTest {
        val dataStore = dataStore()
        dataStore.edit {
            it[stringPreferencesKey("status")] = "unknown"
            it[longPreferencesKey("accumulated_foreground_ms")] = -1
            it[intPreferencesKey("snooze_count")] = -1
            it[longPreferencesKey("next_prompt_at_ms")] = -1
        }
        assertEquals(StarPromptRecord(), StarPromptRepository(dataStore).recordFlow.first())
        dataStore.edit {
            it[longPreferencesKey("accumulated_foreground_ms")] = Long.MAX_VALUE
            it[intPreferencesKey("snooze_count")] = Int.MAX_VALUE
        }
        val repository = StarPromptRepository(dataStore)
        repository.markSnoozed(Long.MAX_VALUE)
        val record = repository.recordFlow.first()
        assertEquals(StarPromptRepository.TRIGGER_FOREGROUND_MS, record.accumulatedForegroundMs)
        assertEquals(Int.MAX_VALUE, record.snoozeCount)
        assertEquals(Long.MAX_VALUE, record.nextPromptAtMs)
    }

    @Test
    fun `snooze delay handles negative and very large counters`() {
        val day = StarPromptRepository.DAY_MS
        assertEquals(3 * day, StarPromptRepository.snoozeDelayMsFor(-1))
        assertEquals(3 * day, StarPromptRepository.snoozeDelayMsFor(0))
        assertEquals(7 * day, StarPromptRepository.snoozeDelayMsFor(1))
        assertEquals(14 * day, StarPromptRepository.snoozeDelayMsFor(2))
        assertEquals(14 * day, StarPromptRepository.snoozeDelayMsFor(Int.MAX_VALUE))
    }
}
