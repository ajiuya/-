package com.aicode.feature.starprompt.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.aicode.core.datastore.preferencesCorruptionHandler
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.starPromptDataStore by preferencesDataStore(
    name = "star_prompt_prefs",
    corruptionHandler = preferencesCorruptionHandler
)

enum class StarPromptStatus(val persisted: String) {
    TRACKING("tracking"),
    SNOOZED("snoozed"),
    STARRED("starred"),
    DISMISSED("dismissed");

    companion object {
        fun fromPersisted(value: String?): StarPromptStatus =
            entries.firstOrNull { it.persisted == value } ?: TRACKING
    }
}

data class StarPromptRecord(
    val status: StarPromptStatus = StarPromptStatus.TRACKING,
    val accumulatedForegroundMs: Long = 0L,
    val snoozeCount: Int = 0,
    val nextPromptAtMs: Long = 0L
)

interface StarPromptStore {
    val recordFlow: Flow<StarPromptRecord>
    suspend fun addForegroundDuration(deltaMs: Long)
    suspend fun markSnoozed(nowMs: Long)
    suspend fun markStarred()
    suspend fun markDismissed()
}

@Singleton
class StarPromptRepository internal constructor(
    private val dataStore: DataStore<Preferences>
) : StarPromptStore {
    @Inject
    constructor(@ApplicationContext context: Context) : this(context.starPromptDataStore)

    companion object {
        const val DAY_MS = 24L * 60L * 60L * 1000L
        const val TRIGGER_FOREGROUND_MS = 3L * 60L * 60L * 1000L
        val SNOOZE_DELAYS_MS = listOf(3L * DAY_MS, 7L * DAY_MS, 14L * DAY_MS)

        fun snoozeDelayMsFor(snoozeCount: Int): Long =
            SNOOZE_DELAYS_MS[snoozeCount.coerceIn(0, SNOOZE_DELAYS_MS.lastIndex)]

        private val KEY_STATUS = stringPreferencesKey("status")
        private val KEY_ACCUMULATED_FOREGROUND_MS = longPreferencesKey("accumulated_foreground_ms")
        private val KEY_SNOOZE_COUNT = intPreferencesKey("snooze_count")
        private val KEY_NEXT_PROMPT_AT_MS = longPreferencesKey("next_prompt_at_ms")
    }

    override val recordFlow: Flow<StarPromptRecord> = dataStore.data.map { prefs ->
        StarPromptRecord(
            status = StarPromptStatus.fromPersisted(prefs[KEY_STATUS]),
            accumulatedForegroundMs = (prefs[KEY_ACCUMULATED_FOREGROUND_MS] ?: 0L)
                .coerceIn(0L, TRIGGER_FOREGROUND_MS),
            snoozeCount = (prefs[KEY_SNOOZE_COUNT] ?: 0).coerceAtLeast(0),
            nextPromptAtMs = (prefs[KEY_NEXT_PROMPT_AT_MS] ?: 0L).coerceAtLeast(0L)
        )
    }

    override suspend fun addForegroundDuration(deltaMs: Long) {
        if (deltaMs <= 0L) return
        dataStore.edit { prefs ->
            if (StarPromptStatus.fromPersisted(prefs[KEY_STATUS]) != StarPromptStatus.TRACKING) return@edit
            val current = (prefs[KEY_ACCUMULATED_FOREGROUND_MS] ?: 0L)
                .coerceIn(0L, TRIGGER_FOREGROUND_MS)
            prefs[KEY_ACCUMULATED_FOREGROUND_MS] = current +
                deltaMs.coerceAtMost(TRIGGER_FOREGROUND_MS - current)
        }
    }

    override suspend fun markSnoozed(nowMs: Long) {
        dataStore.edit { prefs ->
            val status = StarPromptStatus.fromPersisted(prefs[KEY_STATUS])
            if (status == StarPromptStatus.STARRED || status == StarPromptStatus.DISMISSED) return@edit
            val count = (prefs[KEY_SNOOZE_COUNT] ?: 0).coerceAtLeast(0)
            val delayMs = snoozeDelayMsFor(count)
            prefs[KEY_STATUS] = StarPromptStatus.SNOOZED.persisted
            prefs[KEY_SNOOZE_COUNT] = if (count == Int.MAX_VALUE) count else count + 1
            prefs[KEY_NEXT_PROMPT_AT_MS] = nowMs.coerceIn(0L, Long.MAX_VALUE - delayMs) + delayMs
        }
    }

    override suspend fun markStarred() {
        dataStore.edit { it[KEY_STATUS] = StarPromptStatus.STARRED.persisted }
    }

    override suspend fun markDismissed() {
        dataStore.edit { it[KEY_STATUS] = StarPromptStatus.DISMISSED.persisted }
    }
}
