package com.droptab.app.session

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

/** Public, non-secret information about an approved browser session. */
data class ActiveSession(
    val sessionId: String,
    val clientLabel: String,
    val lastActivityAtMillis: Long,
)

enum class PairRequestOutcome {
    PENDING_APPROVAL,
    INVALID_PIN,
    RATE_LIMITED,
    PIN_EXPIRED,
    INVALID_QR_PAIR_TOKEN,
}

data class PairRequestCreation(
    val outcome: PairRequestOutcome,
    val requestId: String? = null,
)

data class PairingCredentials(
    val pin: String,
    val qrPairToken: String,
)

data class PendingPairRequest(
    val requestId: String,
    val clientLabel: String,
    val expiresAtMillis: Long,
)

enum class PairRequestState {
    PENDING_APPROVAL,
    APPROVED,
    REJECTED,
    EXPIRED,
}

data class PairRequestStatus(
    val state: PairRequestState,
    val sessionId: String? = null,
    /** Present only for the first successful status poll after approval. */
    val token: String? = null,
    val tokenDelivered: Boolean = false,
)

enum class TextMessageSource {
    BROWSER,
    PHONE,
}

sealed interface SessionEvent {
    data class TextShared(
        val sessionId: String,
        val text: String,
        val source: TextMessageSource,
    ) : SessionEvent

    data class SessionRevoked(val sessionId: String) : SessionEvent
}

/**
 * In-memory pairing and authorization state for the local-network server.
 * Tokens and WebSocket tickets are stored as SHA-256 digests, not plaintext.
 */
class SessionManager(
    private val pinTtlMillis: Long = DEFAULT_PIN_TTL_MILLIS,
    private val idleTimeoutMillis: Long = DEFAULT_IDLE_TIMEOUT_MILLIS,
    val webSocketTicketTtlMillis: Long = DEFAULT_WEBSOCKET_TICKET_TTL_MILLIS,
    val downloadTicketTtlMillis: Long = DEFAULT_DOWNLOAD_TICKET_TTL_MILLIS,
    private val maxFailedPinAttempts: Int = DEFAULT_MAX_FAILED_PIN_ATTEMPTS,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val secureRandom: SecureRandom = SecureRandom(),
    scope: CoroutineScope? = null,
    private val cleanupIntervalMillis: Long = DEFAULT_CLEANUP_INTERVAL_MILLIS,
    private val qrPairTokenTtlMillis: Long = DEFAULT_QR_PAIR_TOKEN_TTL_MILLIS,
) : AutoCloseable {
    private val lock = Any()
    private val maintenanceScope = scope ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val ownsMaintenanceScope = scope == null
    private val cleanupJob: Job

    private val mutableActiveSessions = MutableStateFlow<List<ActiveSession>>(emptyList())
    val activeSessions: StateFlow<List<ActiveSession>> = mutableActiveSessions.asStateFlow()
    private val mutablePendingRequests = MutableStateFlow<List<PendingPairRequest>>(emptyList())
    val pendingRequests: StateFlow<List<PendingPairRequest>> = mutablePendingRequests.asStateFlow()
    private val mutableEvents = MutableSharedFlow<SessionEvent>(extraBufferCapacity = SESSION_EVENT_BUFFER_CAPACITY)
    val events: SharedFlow<SessionEvent> = mutableEvents.asSharedFlow()

    private var currentPin: PinRecord? = null
    private var currentQrPairToken: QrPairTokenRecord? = null
    private val pairRequests = mutableMapOf<String, PairRequestRecord>()
    private val sessions = mutableMapOf<String, SessionRecord>()
    private val sessionIdByTokenDigest = mutableMapOf<String, String>()
    private val webSocketTickets = mutableMapOf<String, WebSocketTicketRecord>()
    private val downloadTickets = mutableMapOf<String, DownloadTicketRecord>()
    private val connectionClosers = mutableMapOf<String, MutableList<ConnectionRegistration>>()

    init {
        require(pinTtlMillis > 0) { "PIN TTL must be positive" }
        require(qrPairTokenTtlMillis > 0) { "QR pair token TTL must be positive" }
        require(idleTimeoutMillis > 0) { "Idle timeout must be positive" }
        require(webSocketTicketTtlMillis > 0) { "WebSocket ticket TTL must be positive" }
        require(downloadTicketTtlMillis > 0) { "Download ticket TTL must be positive" }
        require(maxFailedPinAttempts > 0) { "Failed PIN attempt limit must be positive" }
        require(cleanupIntervalMillis > 0) { "Cleanup interval must be positive" }
        cleanupJob = maintenanceScope.launch {
            while (isActive) {
                delay(cleanupIntervalMillis)
                pruneExpiredState()
            }
        }
    }

    /** Creates the PIN and its short-lived, one-use QR pairing alternative. */
    fun generatePairingCredentials(): PairingCredentials = synchronized(lock) {
        val now = nowMillis()
        val pin = secureRandom.nextInt(PIN_RANGE).toString().padStart(PIN_LENGTH, '0')
        val qrPairToken = randomToken(QR_PAIR_TOKEN_BYTES)
        currentPin = PinRecord(pin = pin, expiresAtMillis = now + pinTtlMillis)
        currentQrPairToken = QrPairTokenRecord(
            tokenDigest = digest(qrPairToken),
            expiresAtMillis = now + qrPairTokenTtlMillis,
        )
        PairingCredentials(pin, qrPairToken)
    }

    /** Creates the six-digit PIN shown by the phone UI. */
    fun generatePin(): String = generatePairingCredentials().pin

    /** Exposes the currently displayed PIN to trusted in-process UI only. */
    fun currentPin(): String? = synchronized(lock) {
        val now = nowMillis()
        currentPin?.takeIf { it.expiresAtMillis > now && !it.locked }?.pin
    }

    fun requestPair(pin: String, clientLabel: String): PairRequestCreation {
        val callbacks = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val activePin = currentPin
            when {
                activePin == null || activePin.expiresAtMillis <= now -> {
                    currentPin = null
                    PairRequestCreation(PairRequestOutcome.PIN_EXPIRED)
                }
                activePin.locked -> PairRequestCreation(PairRequestOutcome.RATE_LIMITED)
                !constantTimeEquals(activePin.pin, pin) -> {
                    activePin.failedAttempts += 1
                    if (activePin.failedAttempts >= maxFailedPinAttempts) {
                        activePin.locked = true
                        PairRequestCreation(PairRequestOutcome.RATE_LIMITED)
                    } else {
                        PairRequestCreation(PairRequestOutcome.INVALID_PIN)
                    }
                }
                else -> {
                    currentPin = null
                    currentQrPairToken = null
                    createPendingPairRequestLocked(now, clientLabel)
                }
            }
        }
        invokeClosers(callbacks)
        return result
    }

    /** Consumes the QR credential and creates the same approval-gated request as PIN pairing. */
    fun requestPairWithQrToken(qrPairToken: String, clientLabel: String): PairRequestCreation {
        val callbacks = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val activeToken = currentQrPairToken
            if (activeToken == null || qrPairToken.length > MAX_QR_PAIR_TOKEN_LENGTH ||
                !constantTimeEquals(activeToken.tokenDigest, digest(qrPairToken))
            ) {
                PairRequestCreation(PairRequestOutcome.INVALID_QR_PAIR_TOKEN)
            } else {
                currentQrPairToken = null
                currentPin = null
                createPendingPairRequestLocked(now, clientLabel)
            }
        }
        invokeClosers(callbacks)
        return result
    }

    private fun createPendingPairRequestLocked(now: Long, clientLabel: String): PairRequestCreation {
        val requestId = UUID.randomUUID().toString()
        val safeLabel = clientLabel
            .filterNot(Char::isISOControl)
            .take(MAX_CLIENT_LABEL_LENGTH)
            .ifBlank { "Browser" }
        pairRequests[requestId] = PairRequestRecord(
            requestId = requestId,
            clientLabel = safeLabel,
            expiresAtMillis = now + pinTtlMillis,
        )
        publishPendingRequestsLocked()
        return PairRequestCreation(PairRequestOutcome.PENDING_APPROVAL, requestId)
    }

    /** Approves a pending browser request and creates its high-entropy session token. */
    fun approve(requestId: String): Boolean {
        val callbacks = mutableListOf<() -> Unit>()
        val approved = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val request = pairRequests[requestId]
            if (request == null || request.state != PairRequestState.PENDING_APPROVAL || request.expiresAtMillis <= now) {
                false
            } else {
                val token = randomToken(SESSION_TOKEN_BYTES)
                val sessionId = UUID.randomUUID().toString()
                val session = ActiveSession(
                    sessionId = sessionId,
                    clientLabel = request.clientLabel,
                    lastActivityAtMillis = now,
                )
                sessions[sessionId] = SessionRecord(
                    session = session,
                    tokenDigest = digest(token),
                    lastActivityAtMillis = now,
                )
                sessionIdByTokenDigest[digest(token)] = sessionId
                request.state = PairRequestState.APPROVED
                request.sessionId = sessionId
                request.tokenForDelivery = token
                publishPendingRequestsLocked()
                publishActiveSessionsLocked()
                true
            }
        }
        invokeClosers(callbacks)
        return approved
    }

    fun reject(requestId: String): Boolean {
        val callbacks = mutableListOf<() -> Unit>()
        val rejected = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val request = pairRequests[requestId]
            if (request == null || request.state != PairRequestState.PENDING_APPROVAL || request.expiresAtMillis <= now) {
                false
            } else {
                request.state = PairRequestState.REJECTED
                publishPendingRequestsLocked()
                true
            }
        }
        invokeClosers(callbacks)
        return rejected
    }

    fun pairRequestStatus(requestId: String): PairRequestStatus? {
        val callbacks = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val request = pairRequests[requestId] ?: return@synchronized null
            if (request.state == PairRequestState.APPROVED) {
                val token = request.tokenForDelivery
                request.tokenForDelivery = null
                if (token != null) request.tokenDelivered = true
                PairRequestStatus(
                    state = PairRequestState.APPROVED,
                    sessionId = request.sessionId,
                    token = token,
                    tokenDelivered = request.tokenDelivered,
                )
            } else {
                PairRequestStatus(state = request.state)
            }
        }
        invokeClosers(callbacks)
        return result
    }

    /** Validates a bearer token and refreshes the session's idle timer. */
    fun authenticate(token: String): ActiveSession? {
        val callbacks = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val sessionId = sessionIdByTokenDigest[digest(token)]
            val record = sessionId?.let(sessions::get)
            if (record == null) {
                null
            } else {
                record.lastActivityAtMillis = now
                record.session = record.session.copy(lastActivityAtMillis = now)
                publishActiveSessionsLocked()
                record.session
            }
        }
        invokeClosers(callbacks)
        return result
    }

    fun issueWebSocketTicket(sessionId: String): String? {
        val callbacks = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val session = sessions[sessionId]
            if (session == null) {
                null
            } else {
                session.lastActivityAtMillis = now
                session.session = session.session.copy(lastActivityAtMillis = now)
                val ticket = randomToken(WEBSOCKET_TICKET_BYTES)
                webSocketTickets[digest(ticket)] = WebSocketTicketRecord(
                    sessionId = sessionId,
                    expiresAtMillis = now + webSocketTicketTtlMillis,
                )
                publishActiveSessionsLocked()
                ticket
            }
        }
        invokeClosers(callbacks)
        return result
    }

    /** Issues a short-lived, one-use ticket bound to one active session and file. */
    fun issueDownloadTicket(sessionId: String, fileId: String): String? {
        val callbacks = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val session = sessions[sessionId]
            if (session == null) {
                null
            } else {
                val ticket = randomToken(DOWNLOAD_TICKET_BYTES)
                downloadTickets[digest(ticket)] = DownloadTicketRecord(
                    sessionId = sessionId,
                    fileId = fileId,
                    expiresAtMillis = now + downloadTicketTtlMillis,
                )
                session.lastActivityAtMillis = now
                session.session = session.session.copy(lastActivityAtMillis = now)
                publishActiveSessionsLocked()
                ticket
            }
        }
        invokeClosers(callbacks)
        return result
    }

    /** Consumes a ticket whether valid, expired, or requested for a different file. */
    fun consumeDownloadTicket(ticket: String, fileId: String): ActiveSession? {
        val callbacks = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val record = downloadTickets.remove(digest(ticket))
            val session = record
                ?.takeIf { it.expiresAtMillis > now && it.fileId == fileId }
                ?.let { sessions[it.sessionId] }
            if (session == null) {
                null
            } else {
                session.lastActivityAtMillis = now
                session.session = session.session.copy(lastActivityAtMillis = now)
                publishActiveSessionsLocked()
                session.session
            }
        }
        invokeClosers(callbacks)
        return result
    }

    /** Consumes a WebSocket ticket even when it is expired or belongs to a revoked session. */
    fun consumeWebSocketTicket(ticket: String): ActiveSession? {
        val callbacks = mutableListOf<() -> Unit>()
        val result = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val ticketRecord = webSocketTickets.remove(digest(ticket))
            val session = ticketRecord
                ?.takeIf { it.expiresAtMillis > now }
                ?.let { sessions[it.sessionId] }
            if (session == null) {
                null
            } else {
                session.lastActivityAtMillis = now
                session.session = session.session.copy(lastActivityAtMillis = now)
                publishActiveSessionsLocked()
                session.session
            }
        }
        invokeClosers(callbacks)
        return result
    }

    /** Updates activity for messages received on an already-authorized socket. */
    fun touchSession(sessionId: String): Boolean {
        val callbacks = mutableListOf<() -> Unit>()
        val touched = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val session = sessions[sessionId]
            if (session == null) {
                false
            } else {
                session.lastActivityAtMillis = now
                session.session = session.session.copy(lastActivityAtMillis = now)
                publishActiveSessionsLocked()
                true
            }
        }
        invokeClosers(callbacks)
        return touched
    }

    /** Registers a synchronous close callback; returns null if the session is no longer active. */
    fun registerConnection(sessionId: String, close: () -> Unit): AutoCloseable? {
        val callbacks = mutableListOf<() -> Unit>()
        val registration = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            if (sessionId !in sessions) {
                null
            } else {
                val entry = ConnectionRegistration(close)
                connectionClosers.getOrPut(sessionId, ::mutableListOf).add(entry)
                AutoCloseable {
                    synchronized(lock) {
                        connectionClosers[sessionId]?.let { registrations ->
                            registrations.remove(entry)
                            if (registrations.isEmpty()) connectionClosers.remove(sessionId)
                        }
                    }
                }
            }
        }
        invokeClosers(callbacks)
        return registration
    }

    /** Publishes browser-originated text to phone-side event collectors. */
    suspend fun receiveTextFromBrowser(sessionId: String, text: String): Boolean =
        publishText(sessionId, text, TextMessageSource.BROWSER)

    /** Publishes phone-originated text for delivery to active browser WebSockets. */
    suspend fun sendTextToSession(sessionId: String, text: String): Boolean =
        publishText(sessionId, text, TextMessageSource.PHONE)

    private suspend fun publishText(sessionId: String, text: String, source: TextMessageSource): Boolean {
        if (text.toByteArray(StandardCharsets.UTF_8).size > MAX_TEXT_MESSAGE_BYTES) return false
        val callbacks = mutableListOf<() -> Unit>()
        val accepted = synchronized(lock) {
            val now = nowMillis()
            callbacks += pruneExpiredStateLocked(now)
            val session = sessions[sessionId]
            if (session == null) {
                false
            } else {
                session.lastActivityAtMillis = now
                session.session = session.session.copy(lastActivityAtMillis = now)
                publishActiveSessionsLocked()
                true
            }
        }
        invokeClosers(callbacks)
        if (!accepted) return false
        mutableEvents.emit(SessionEvent.TextShared(sessionId, text, source))
        return true
    }

    fun revokeSession(sessionId: String): Boolean {
        val callbacks = synchronized(lock) {
            removeSessionLocked(sessionId)
        }
        val revoked = callbacks != null
        invokeClosers(callbacks.orEmpty())
        return revoked
    }

    /** Immediately invalidates PINs, pending requests, sessions, tickets, and open sockets. */
    fun invalidateAll() {
        val callbacks = synchronized(lock) {
            val allClosers = connectionClosers.values.flatten().map { it.close }
            currentPin = null
            currentQrPairToken = null
            pairRequests.clear()
            sessions.keys.toList().forEach { mutableEvents.tryEmit(SessionEvent.SessionRevoked(it)) }
            sessions.clear()
            sessionIdByTokenDigest.clear()
            webSocketTickets.clear()
            downloadTickets.clear()
            connectionClosers.clear()
            mutableActiveSessions.value = emptyList()
            allClosers
        }
        invokeClosers(callbacks)
    }

    override fun close() {
        invalidateAll()
        cleanupJob.cancel()
        if (ownsMaintenanceScope) maintenanceScope.cancel()
    }

    private fun pruneExpiredState() {
        val callbacks = synchronized(lock) { pruneExpiredStateLocked(nowMillis()) }
        invokeClosers(callbacks)
    }

    private fun pruneExpiredStateLocked(now: Long): List<() -> Unit> {
        if (currentPin?.expiresAtMillis?.let { it <= now } == true) currentPin = null
        if (currentQrPairToken?.expiresAtMillis?.let { it <= now } == true) currentQrPairToken = null

        pairRequests.entries.removeAll { (_, request) ->
            if (request.state == PairRequestState.PENDING_APPROVAL && request.expiresAtMillis <= now) {
                request.state = PairRequestState.EXPIRED
            }
            request.expiresAtMillis + PAIR_REQUEST_RETENTION_MILLIS <= now
        }
        publishPendingRequestsLocked()
        webSocketTickets.entries.removeAll { (_, ticket) -> ticket.expiresAtMillis <= now }
        downloadTickets.entries.removeAll { (_, ticket) -> ticket.expiresAtMillis <= now }

        val expiredIds = sessions.values
            .filter { now - it.lastActivityAtMillis >= idleTimeoutMillis }
            .map { it.session.sessionId }
        val callbacks = expiredIds.flatMap { removeSessionLocked(it).orEmpty() }
        if (expiredIds.isNotEmpty()) publishActiveSessionsLocked()
        return callbacks
    }

    private fun removeSessionLocked(sessionId: String): List<() -> Unit>? {
        val session = sessions.remove(sessionId) ?: return null
        sessionIdByTokenDigest.remove(session.tokenDigest)
        webSocketTickets.entries.removeAll { (_, ticket) -> ticket.sessionId == sessionId }
        downloadTickets.entries.removeAll { (_, ticket) -> ticket.sessionId == sessionId }
        mutableEvents.tryEmit(SessionEvent.SessionRevoked(sessionId))
        publishActiveSessionsLocked()
        return connectionClosers.remove(sessionId)?.map { it.close }.orEmpty()
    }

    private fun publishActiveSessionsLocked() {
        mutableActiveSessions.value = sessions.values
            .map { it.session }
            .sortedByDescending { it.lastActivityAtMillis }
    }

    private fun publishPendingRequestsLocked() {
        mutablePendingRequests.value = pairRequests.values
            .filter { it.state == PairRequestState.PENDING_APPROVAL }
            .map { PendingPairRequest(it.requestId, it.clientLabel, it.expiresAtMillis) }
            .sortedBy { it.expiresAtMillis }
    }

    private fun invokeClosers(callbacks: List<() -> Unit>) {
        callbacks.forEach { callback -> runCatching(callback) }
    }

    private fun randomToken(sizeBytes: Int): String {
        val bytes = ByteArray(sizeBytes)
        secureRandom.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun digest(value: String): String = MessageDigest
        .getInstance("SHA-256")
        .digest(value.toByteArray(StandardCharsets.UTF_8))
        .joinToString("") { byte -> "%02x".format(byte) }

    private fun constantTimeEquals(expected: String, actual: String): Boolean = MessageDigest.isEqual(
        expected.toByteArray(StandardCharsets.US_ASCII),
        actual.toByteArray(StandardCharsets.US_ASCII),
    )

    private data class PinRecord(
        val pin: String,
        val expiresAtMillis: Long,
        var failedAttempts: Int = 0,
        var locked: Boolean = false,
    )

    private data class QrPairTokenRecord(
        val tokenDigest: String,
        val expiresAtMillis: Long,
    )

    private data class PairRequestRecord(
        val requestId: String,
        val clientLabel: String,
        val expiresAtMillis: Long,
        var state: PairRequestState = PairRequestState.PENDING_APPROVAL,
        var sessionId: String? = null,
        var tokenForDelivery: String? = null,
        var tokenDelivered: Boolean = false,
    )

    private data class SessionRecord(
        var session: ActiveSession,
        val tokenDigest: String,
        var lastActivityAtMillis: Long,
    )

    private data class WebSocketTicketRecord(
        val sessionId: String,
        val expiresAtMillis: Long,
    )

    private data class DownloadTicketRecord(
        val sessionId: String,
        val fileId: String,
        val expiresAtMillis: Long,
    )

    private data class ConnectionRegistration(val close: () -> Unit)

    companion object {
        const val DEFAULT_PIN_TTL_MILLIS = 3 * 60 * 1000L
        const val DEFAULT_QR_PAIR_TOKEN_TTL_MILLIS = 60 * 1000L
        const val DEFAULT_IDLE_TIMEOUT_MILLIS = 20 * 60 * 1000L
        const val DEFAULT_WEBSOCKET_TICKET_TTL_MILLIS = 30 * 1000L
        const val DEFAULT_DOWNLOAD_TICKET_TTL_MILLIS = 30 * 1000L
        const val DEFAULT_MAX_FAILED_PIN_ATTEMPTS = 5
        const val DEFAULT_CLEANUP_INTERVAL_MILLIS = 30 * 1000L
        const val SESSION_TOKEN_BYTES = 32
        const val WEBSOCKET_TICKET_BYTES = 32
        const val DOWNLOAD_TICKET_BYTES = 32
        const val QR_PAIR_TOKEN_BYTES = 32
        const val MAX_TEXT_MESSAGE_BYTES = 64 * 1024
        private const val SESSION_EVENT_BUFFER_CAPACITY = 128
        private const val PIN_RANGE = 1_000_000
        private const val PIN_LENGTH = 6
        private const val MAX_CLIENT_LABEL_LENGTH = 80
        private const val MAX_QR_PAIR_TOKEN_LENGTH = 128
        private const val PAIR_REQUEST_RETENTION_MILLIS = 5 * 60 * 1000L
    }
}
