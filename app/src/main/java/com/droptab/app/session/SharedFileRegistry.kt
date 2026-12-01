package com.droptab.app.session

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** In-memory allowlist and session ownership metadata for explicitly shared files. */
data class SharedFileEntry(
    val fileId: String,
    val sessionId: String,
    val displayName: String? = null,
    val sizeBytes: Long? = null,
    val sha256: String? = null,
    val mimeType: String? = null,
    /** Path relative to a user-selected SAF folder, with forward slashes only. */
    val relativePath: String? = null,
)

class SharedFileRegistry {
    private val entries = ConcurrentHashMap<String, SharedFileEntry>()
    private val mutableEntries = MutableStateFlow<List<SharedFileEntry>>(emptyList())
    val entriesState: StateFlow<List<SharedFileEntry>> = mutableEntries.asStateFlow()

    @Synchronized
    fun register(entry: SharedFileEntry) {
        entries[entry.fileId] = entry
        publishEntries()
    }

    fun find(fileId: String): SharedFileEntry? = entries[fileId]

    fun listForSession(sessionId: String): List<SharedFileEntry> =
        entries.values.filter { it.sessionId == sessionId }.sortedBy { it.fileId }

    @Synchronized
    fun remove(fileId: String): SharedFileEntry? = entries.remove(fileId).also {
        if (it != null) publishEntries()
    }

    @Synchronized
    fun removeForSession(sessionId: String) {
        val removed = entries.entries.removeAll { (_, entry) -> entry.sessionId == sessionId }
        if (removed) publishEntries()
    }

    @Synchronized
    fun clear() {
        if (entries.isNotEmpty()) {
            entries.clear()
            publishEntries()
        }
    }

    private fun publishEntries() {
        mutableEntries.value = entries.values.sortedBy { it.fileId }
    }
}
