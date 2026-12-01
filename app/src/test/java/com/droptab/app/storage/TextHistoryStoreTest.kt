package com.droptab.app.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TextHistoryStoreTest {
    @Test
    fun historyKeepsOnlyTheNewestFiftyRecords() {
        val existing = (55 downTo 1).map { index ->
            TextHistoryEntry(
                id = "entry-$index",
                source = "PC",
                text = "message-$index",
                createdAtMillis = index.toLong(),
            )
        }
        val newest = TextHistoryEntry("entry-56", "Phone", "message-56", 56L)

        val result = appendTextHistoryEntry(existing, newest)

        assertEquals(50, result.size)
        assertEquals("entry-56", result.first().id)
        assertEquals("entry-7", result.last().id)
    }
}
