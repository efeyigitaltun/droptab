package com.droptab.app.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PendingTransferRecord(
    val uri: String,
    val createdAtMillis: Long,
)

interface PendingTransferStore {
    suspend fun save(record: PendingTransferRecord)
    suspend fun remove(uri: String)
    suspend fun records(): List<PendingTransferRecord>
}

private val Context.pendingTransferDataStore by preferencesDataStore(name = "pending_transfers")

/** Preferences DataStore registry for MediaStore writes that have not yet been reconciled. */
class DataStorePendingTransferStore(context: Context) : PendingTransferStore {
    private val dataStore: DataStore<Preferences> = context.pendingTransferDataStore
    private val recordsKey = stringPreferencesKey("records")
    private val json = Json

    override suspend fun save(record: PendingTransferRecord) {
        dataStore.edit { preferences ->
            val current = decode(preferences[recordsKey])
                .filterNot { it.uri == record.uri }
            preferences[recordsKey] = json.encodeToString(current + record)
        }
    }

    override suspend fun remove(uri: String) {
        dataStore.edit { preferences ->
            val current = decode(preferences[recordsKey]).filterNot { it.uri == uri }
            if (current.isEmpty()) preferences.remove(recordsKey)
            else preferences[recordsKey] = json.encodeToString(current)
        }
    }

    override suspend fun records(): List<PendingTransferRecord> =
        decode(dataStore.data.first()[recordsKey])

    private fun decode(encoded: String?): List<PendingTransferRecord> {
        if (encoded == null) return emptyList()
        return try {
            json.decodeFromString(encoded)
        } catch (failure: SerializationException) {
            throw IllegalStateException("Pending transfer registry is unreadable", failure)
        }
    }
}
