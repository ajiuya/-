package com.aicode.feature.settings.data.repository

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.aicode.feature.agent.domain.model.ReasoningEffort
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GeneralReasoningSettingsTest {
    companion object {
        @ClassRule @JvmField val temporary = TemporaryFolder()
        private val context: Context by lazy {
            val files = temporary.newFolder("files")
            mockk<Context>().also {
                every { it.applicationContext } returns it
                every { it.filesDir } returns files
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun generalStore(): DataStore<Preferences> {
        val getter = Class.forName("com.aicode.feature.settings.data.repository.GeneralSettingsRepositoryKt")
            .getDeclaredMethod("getGeneralDataStore", Context::class.java).apply { isAccessible = true }
        return getter.invoke(null, context) as DataStore<Preferences>
    }

    @Test
    fun missingReasoningPreferencePreservesTheCollapsedDefault() = runTest {
        generalStore().edit { it.remove(booleanPreferencesKey("auto_expand_reasoning")) }
        val repository = GeneralSettingsRepository(context)
        assertFalse(repository.autoExpandReasoning())
        assertFalse(repository.autoExpandReasoningFlow.first())
    }

    @Test
    fun missingOrInvalidCompactionEffortFallsBackToLow() = runTest {
        val key = stringPreferencesKey("compaction_reasoning_effort")
        val store = generalStore()
        val repository = GeneralSettingsRepository(context)
        store.edit { it.remove(key) }
        assertEquals(ReasoningEffort.LOW, repository.compactionReasoningEffort())
        store.edit { it[key] = "unknown" }
        assertEquals(ReasoningEffort.LOW, repository.compactionReasoningEffortFlow.first())
        store.edit { it[intPreferencesKey(key.name)] = 3 }
        assertEquals(ReasoningEffort.LOW, repository.compactionReasoningEffort())
        repository.setCompactionReasoningEffort(ReasoningEffort.HIGH)
        repository.restoreCompactionReasoningEffort("invalid")
        assertEquals(ReasoningEffort.LOW, repository.compactionReasoningEffort())
    }

    @Test
    fun compactionEffortPersistsAndRestoresIndependentlyOfThreshold() = runTest {
        val repository = GeneralSettingsRepository(context)
        repository.setCompactionThresholdPercent(76)
        for (effort in ReasoningEffort.entries) {
            repository.setCompactionReasoningEffort(effort)
            assertEquals(effort, GeneralSettingsRepository(context).compactionReasoningEffort())
            val snapshot = repository.compactionReasoningEffortSnapshot()
            assertEquals(effort.name, snapshot)
            repository.setCompactionReasoningEffort(ReasoningEffort.LOW)
            repository.restoreCompactionReasoningEffort(snapshot)
            assertEquals(effort, repository.compactionReasoningEffortFlow.first())
        }
        assertEquals(76, repository.compactionThresholdPercent())
    }

    @Test
    fun reasoningPreferencePersistsInBothDirectionsAcrossRepositoryInstances() = runTest {
        val repository = GeneralSettingsRepository(context)
        for (enabled in listOf(true, false, true, false)) {
            repository.setAutoExpandReasoning(enabled)
            assertEquals(enabled, repository.autoExpandReasoningFlow.first())
            assertEquals(enabled, GeneralSettingsRepository(context).autoExpandReasoning())
        }
    }

    @Test
    fun reasoningPreferenceDoesNotChangeTypingRateOrOtherInputSettings() = runTest {
        val repository = GeneralSettingsRepository(context)
        repository.setTypewriterCharsPerSecond(173)
        repository.setEnterToSend(true)
        repository.setCompactionThresholdPercent(85)
        repository.setAutoExpandReasoning(true)
        assertTrue(repository.autoExpandReasoning())
        repository.setAutoExpandReasoning(false)
        assertEquals(173, repository.typewriterCharsPerSecond())
        assertTrue(repository.enterToSendFlow.first())
        assertEquals(85, repository.compactionThresholdPercent())
    }
}
