package com.droptab.app.server

import java.io.InputStream

/** Opens one of the bundled web assets; JVM tests can provide streams without Android APIs. */
fun interface WebAssetProvider {
    fun open(path: String): InputStream?
}
