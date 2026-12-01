package com.droptab.app.service

import android.content.Intent
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ShareIntentParserTest {
    @Test
    fun parsesSingleUriAndSharedText() {
        val result = ShareIntentParser.parse(
            action = Intent.ACTION_SEND,
            singleUri = "content://provider/document/one",
            sharedText = "note for the PC",
        )

        assertEquals(
            ShareIntentParseResult.Shared(
                SharedContent(listOf("content://provider/document/one"), "note for the PC"),
            ),
            result,
        )
    }

    @Test
    fun parsesMultipleUrisAndMergesClipDataWithoutDuplicates() {
        val result = ShareIntentParser.parse(
            action = Intent.ACTION_SEND_MULTIPLE,
            multipleUris = listOf("content://provider/one", "content://provider/two"),
            clipDataUris = listOf("content://provider/two", "content://provider/three"),
        )

        assertEquals(
            ShareIntentParseResult.Shared(
                SharedContent(
                    listOf("content://provider/one", "content://provider/two", "content://provider/three"),
                    null,
                ),
            ),
            result,
        )
    }

    @Test
    fun parsesTextOnlySharesAndIgnoresUnsupportedUris() {
        assertEquals(
            ShareIntentParseResult.Shared(SharedContent(emptyList(), "https://example.test/item")),
            ShareIntentParser.parse(Intent.ACTION_SEND, sharedText = "https://example.test/item"),
        )
        assertEquals(
            ShareIntentParseResult.Empty,
            ShareIntentParser.parse(Intent.ACTION_SEND, singleUri = "file:///sdcard/private.txt"),
        )
        assertEquals(ShareIntentParseResult.Unsupported, ShareIntentParser.parse(Intent.ACTION_VIEW))
    }

    @Test
    fun expiredUriPermissionProducesReselectionStateInsteadOfThrowing() {
        val result = ShareIntentParser.readUri("content://provider/document/expired") {
            throw SecurityException("temporary read grant expired")
        }

        val reselection = assertInstanceOf(ShareUriReadResult.RequiresReselection::class.java, result)
        assertEquals("content://provider/document/expired", reselection.uri)
        assertTrue(reselection.message.contains("yeniden seçin"))
    }
}
