package com.droptab.app.service

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/** Ordered, bounded shutdown used by both the user stop action and FGS timeout. */
class ServiceShutdownController(
    private val stopAccepting: () -> Unit,
    private val cancelTransfers: () -> Unit,
    private val invalidateSessions: () -> Unit,
    private val stopServer: suspend (gracePeriodMillis: Long, timeoutMillis: Long) -> Unit,
    private val stopService: () -> Unit,
    private val shutdownDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val started = AtomicBoolean(false)

    suspend fun shutdown() {
        if (!started.compareAndSet(false, true)) return

        try {
            stopAccepting()
            cancelTransfers()
            invalidateSessions()
            withTimeoutOrNull(MAX_SHUTDOWN_MILLIS) {
                withContext(shutdownDispatcher) {
                    stopServer(SERVER_GRACE_PERIOD_MILLIS, SERVER_TIMEOUT_MILLIS)
                }
            }
        } finally {
            stopService()
        }
    }

    companion object {
        const val SERVER_GRACE_PERIOD_MILLIS = 1_000L
        const val SERVER_TIMEOUT_MILLIS = 1_000L
        const val MAX_SHUTDOWN_MILLIS = 1_500L
    }
}
