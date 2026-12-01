package com.droptab.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class UiFormattersTest {
    @Test
    fun formatsByteCountsUsingLongRangeAndBinaryUnits() {
        assertEquals("0 B", formatByteCount(0L))
        assertEquals("1.00 KB", formatByteCount(1_024L))
        assertEquals("2.00 GB", formatByteCount(2L * 1_024L * 1_024L * 1_024L))
        assertEquals("3.25 GB", formatByteCount(3_489_660_928L))
    }

    @Test
    fun groupsSixDigitPin() {
        assertEquals("123 456", formatPairingPin("123456"))
        assertEquals("123 456", formatPairingPin("PIN: 123 456"))
    }
}
