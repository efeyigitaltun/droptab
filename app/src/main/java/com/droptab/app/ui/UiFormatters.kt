package com.droptab.app.ui

import java.util.Locale

/** Human-readable binary byte units with stable, locale-independent decimal precision. */
fun formatByteCount(bytes: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB", "PB")
    var amount = bytes.coerceAtLeast(0L).toDouble()
    var unitIndex = 0
    while (amount >= 1024.0 && unitIndex < units.lastIndex) {
        amount /= 1024.0
        unitIndex += 1
    }
    return if (unitIndex == 0) {
        "${amount.toLong()} ${units[unitIndex]}"
    } else {
        String.format(Locale.US, "%.2f %s", amount, units[unitIndex])
    }
}

/** Groups a six-digit pairing PIN as 123 456 without exposing other characters. */
fun formatPairingPin(pin: String): String = pin
    .filter(Char::isDigit)
    .take(6)
    .chunked(3)
    .joinToString(" ")
