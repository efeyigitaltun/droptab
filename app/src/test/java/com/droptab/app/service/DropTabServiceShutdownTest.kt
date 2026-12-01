package com.droptab.app.service

import com.droptab.app.session.SessionManager
import com.droptab.app.storage.TransferDirection
import com.droptab.app.storage.TransferProgressTracker
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DropTabServiceShutdownTest {
    @Test
    fun userStopRejectsWorkCancelsTransferClosesSessionsAndStopsServerQuickly() = runTest {
        val manager = SessionManager()
        val credentials = approveOneSession(manager)
        var socketClosed = false
        manager.registerConnection(credentials.first) { socketClosed = true }
        val tracker = TransferProgressTracker()
        val activeTransfer = Job()
        tracker.begin("transfer-1", TransferDirection.UPLOAD, "large.bin", 4_000L, activeTransfer)
        val events = mutableListOf<String>()
        var serverClosedAt = -1L

        val controller = controller(
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            stopAccepting = { events += "not-accepting" },
            cancelTransfers = {
                tracker.cancelAllTransfers()
                events += "transfers-cancelled"
            },
            invalidateSessions = {
                manager.invalidateAll()
                events += "sessions-invalidated"
            },
            stopServer = { grace, timeout ->
                assertEquals(ServiceShutdownController.SERVER_GRACE_PERIOD_MILLIS, grace)
                assertEquals(ServiceShutdownController.SERVER_TIMEOUT_MILLIS, timeout)
                serverClosedAt = testScheduler.currentTime
                events += "server-closed"
            },
            stopService = { events += "service-stopped" },
        )

        controller.shutdown()

        assertEquals(
            listOf("not-accepting", "transfers-cancelled", "sessions-invalidated", "server-closed", "service-stopped"),
            events,
        )
        assertFalse(activeTransfer.isActive)
        assertEquals("CANCELLED", tracker.progress.value.single().status.name)
        assertTrue(socketClosed, "Invalidating sessions must close registered WebSockets")
        assertTrue(manager.activeSessions.value.isEmpty())
        assertTrue(serverClosedAt in 0..ServiceShutdownController.MAX_SHUTDOWN_MILLIS)
        manager.close()
    }

    @Test
    fun timeoutPathAlwaysStopsServiceWhenServerShutdownExceedsGraceWindow() = runTest {
        val events = mutableListOf<String>()
        val controller = controller(
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            stopAccepting = { events += "not-accepting" },
            cancelTransfers = { events += "transfers-cancelled" },
            invalidateSessions = { events += "sessions-invalidated" },
            stopServer = { _, _ ->
                events += "server-shutdown-started"
                delay(10_000)
            },
            stopService = { events += "service-stopped" },
        )

        val shutdown = launch(UnconfinedTestDispatcher(testScheduler)) { controller.shutdown() }
        runCurrent()
        advanceTimeBy(ServiceShutdownController.MAX_SHUTDOWN_MILLIS)
        runCurrent()
        shutdown.join()

        assertEquals("service-stopped", events.last())
        assertTrue(events.contains("server-shutdown-started"))
        assertTrue(testScheduler.currentTime <= ServiceShutdownController.MAX_SHUTDOWN_MILLIS)
    }

    @Test
    fun repeatedStopRequestsRunShutdownOnlyOnce() = runTest {
        val events = mutableListOf<String>()
        val controller = controller(
            dispatcher = UnconfinedTestDispatcher(testScheduler),
            stopAccepting = { events += "not-accepting" },
            cancelTransfers = { events += "transfers-cancelled" },
            invalidateSessions = { events += "sessions-invalidated" },
            stopServer = { _, _ -> events += "server-closed" },
            stopService = { events += "service-stopped" },
        )

        controller.shutdown()
        controller.shutdown()

        assertEquals(1, events.count { it == "server-closed" })
        assertEquals(1, events.count { it == "service-stopped" })
    }

    private fun controller(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        stopAccepting: () -> Unit,
        cancelTransfers: () -> Unit,
        invalidateSessions: () -> Unit,
        stopServer: suspend (Long, Long) -> Unit,
        stopService: () -> Unit,
    ) = ServiceShutdownController(
        stopAccepting = stopAccepting,
        cancelTransfers = cancelTransfers,
        invalidateSessions = invalidateSessions,
        stopServer = stopServer,
        stopService = stopService,
        shutdownDispatcher = dispatcher,
    )

    private fun approveOneSession(manager: SessionManager): Pair<String, String> {
        val pin = manager.generatePin()
        val requestId = requireNotNull(manager.requestPair(pin, "Shutdown test").requestId)
        check(manager.approve(requestId))
        val status = requireNotNull(manager.pairRequestStatus(requestId))
        return requireNotNull(status.sessionId) to requireNotNull(status.token)
    }
}
