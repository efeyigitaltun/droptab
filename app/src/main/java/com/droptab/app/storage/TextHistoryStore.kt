package com.droptab.app.storage

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class TextHistoryEntry(
    val id: String,
    val source: String,
    val text: String,
    val createdAtMillis: Long,
)

data class TextHistorySnapshot(
    val enabled: Boolean = false,
    val entries: List<TextHistoryEntry> = emptyList(),
)

fun appendTextHistoryEntry(
    entries: List<TextHistoryEntry>,
    newEntry: TextHistoryEntry,
    limit: Int = DataStoreTextHistoryStore.MAX_TEXT_HISTORY_ENTRIES,
): List<TextHistoryEntry> {
    require(limit >= 0)
    return (listOf(newEntry) + entries).take(limit)
}

private val Context.textHistoryDataStore by preferencesDataStore(name = "text_history")

/** Opt-in, on-device history. Records are written only when enabled by a Pro user. */
class DataStoreTextHistoryStore(context: Context) {
    private val dataStore = context.applicationContext.textHistoryDataStore
    private val enabledKey = booleanPreferencesKey("enabled")
    private val entriesKey = stringPreferencesKey("entries")
    private val json = Json

    val snapshots: Flow<TextHistorySnapshot> = dataStore.data.map { preferences ->
        TextHistorySnapshot(
            enabled = preferences[enabledKey] ?: false,
            entries = decode(preferences[entriesKey]),
        )
    }

    suspend fun setEnabled(enabled: Boolean) {
        dataStore.edit { it[enabledKey] = enabled }
    }

    suspend fun record(source: String, text: String, createdAtMillis: Long = System.currentTimeMillis()) {
        if (text.isBlank()) return
        dataStore.edit { preferences ->
            if (preferences[enabledKey] != true) return@edit
            val entry = TextHistoryEntry(
                id = "$createdAtMillis-${text.hashCode()}",
                source = source.take(80),
                text = text.take(MAX_HISTORY_TEXT_LENGTH),
                createdAtMillis = createdAtMillis,
            )
            preferences[entriesKey] = json.encodeToString(
                appendTextHistoryEntry(decode(preferences[entriesKey]), entry),
            )
        }
    }

    suspend fun clear() {
        dataStore.edit { it.remove(entriesKey) }
    }

    private fun decode(encoded: String?): List<TextHistoryEntry> {
        if (encoded.isNullOrBlank()) return emptyList()
        return try {
            json.decodeFromString<List<TextHistoryEntry>>(encoded).take(MAX_TEXT_HISTORY_ENTRIES)
        } catch (_: SerializationException) {
            emptyList()
        }
    }

    companion object {
        const val MAX_TEXT_HISTORY_ENTRIES = 50
        const val MAX_HISTORY_TEXT_LENGTH = 65_536
    }
}
