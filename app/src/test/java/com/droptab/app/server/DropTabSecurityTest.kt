package com.droptab.app.server

import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.OutputStream
import java.util.zip.ZipInputStream
import com.droptab.app.storage.PendingTransferFile
import com.droptab.app.storage.StoredTransferFile
import com.droptab.app.storage.TransferStorage
import com.droptab.app.session.PairRequestState
import com.droptab.app.session.SessionEvent
import com.droptab.app.session.SessionManager
import com.droptab.app.session.SharedFileEntry
import com.droptab.app.session.SharedFileRegistry
import com.droptab.app.session.TextMessageSource

class DropTabSecurityTest {
    private val managers = mutableListOf<SessionManager>()

    @Test
    fun staticWebAssetsArePublicButStillValidateHost() = testApplication {
        val provider = WebAssetProvider { path -> ByteArrayInputStream("asset:$path".toByteArray()) }
        val manager = newManager()
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST),
                webAssetProvider = provider,
            )
        }

        val assets = listOf(
            "/" to "text/html",
            "/styles.css" to "text/css",
            "/app.js" to "text/javascript",
        )
        assets.forEach { (path, contentType) ->
            val response = client.get(path) { localHeaders() }
            assertEquals(HttpStatusCode.OK, response.status)
            assertTrue(response.headers[HttpHeaders.ContentType]!!.contains(contentType))
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            assertTrue(response.bodyAsText().startsWith("asset:"))

            val rejected = client.get(path) { localHeaders(host = "192.0.2.1:8080") }
            assertEquals(HttpStatusCode.Forbidden, rejected.status)
        }
    }

    @Test
    fun droptabLocalHostAndOriginAreAllowedButUnknownNamesAreRejected() = testApplication {
        val provider = WebAssetProvider { path -> ByteArrayInputStream("asset:$path".toByteArray()) }
        val manager = newManager()
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST, MDNS_HOST),
                webAssetProvider = provider,
            )
        }

        val accepted = client.get("/") { localHeaders(host = MDNS_HOST, origin = MDNS_ORIGIN) }
        val unknownHost = client.get("/") { localHeaders(host = "fake.local:8080", origin = MDNS_ORIGIN) }
        val unknownOrigin = client.get("/") { localHeaders(host = MDNS_HOST, origin = "http://fake.local:8080") }

        assertEquals(HttpStatusCode.OK, accepted.status)
        assertEquals(HttpStatusCode.Forbidden, unknownHost.status)
        assertEquals(HttpStatusCode.Forbidden, unknownOrigin.status)
    }

    @AfterEach
    fun closeManagers() {
        managers.forEach(SessionManager::close)
        managers.clear()
    }

    @Test
    fun protectedHttpEndpointsRequireBearerToken() = testApplication {
        val manager = newManager()
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }

        val me = client.get("/api/session/me") { localHeaders() }
        val ticket = client.post("/api/ws-ticket") { localHeaders() }
        val file = client.get("/api/files/example") { localHeaders() }

        assertEquals(HttpStatusCode.Unauthorized, me.status)
        assertEquals(HttpStatusCode.Unauthorized, ticket.status)
        assertEquals(HttpStatusCode.Unauthorized, file.status)
    }

    @Test
    fun proEntitlementAndZipTicketAreProtectedAndCheckedAtRequestTime() = testApplication {
        val manager = newManager()
        var entitled = false
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST),
                isProEntitled = { entitled },
            )
        }
        val credentials = pairAndApprove(client, manager)

        val anonymousEntitlement = client.get("/api/entitlement") { localHeaders() }
        val anonymousTicket = client.post("/api/files/zip-ticket") { localHeaders() }
        val freeEntitlement = client.get("/api/entitlement") {
            localHeaders()
            bearerAuth(credentials.token)
        }
        val freeTicket = client.post("/api/files/zip-ticket") {
            localHeaders()
            bearerAuth(credentials.token)
        }

        assertEquals(HttpStatusCode.Unauthorized, anonymousEntitlement.status)
        assertEquals(HttpStatusCode.Unauthorized, anonymousTicket.status)
        assertEquals(HttpStatusCode.OK, freeEntitlement.status)
        assertEquals("false", json(freeEntitlement.bodyAsText())["isPro"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.PaymentRequired, freeTicket.status)

        entitled = true
        val proEntitlement = client.get("/api/entitlement") {
            localHeaders()
            bearerAuth(credentials.token)
        }
        val proTicket = client.post("/api/files/zip-ticket") {
            localHeaders()
            bearerAuth(credentials.token)
        }
        assertEquals("true", json(proEntitlement.bodyAsText())["isPro"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, proTicket.status)
        assertNotNull(json(proTicket.bodyAsText())["ticket"])
    }

    @Test
    fun proZipTicketStreamsOnlySessionFilesAndCanOnlyBeUsedOnce() = testApplication {
        val manager = newManager()
        val files = SharedFileRegistry()
        val storage = InMemoryZipStorage(
            mapOf(
                "owned-a" to ("report.txt" to "A report".toByteArray()),
                "owned-b" to ("report.txt" to "Another report".toByteArray()),
                "other-session" to ("secret.txt" to "private".toByteArray()),
            ),
        )
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST),
                sharedFiles = files,
                transferStorage = storage,
                isProEntitled = { true },
            )
        }

        val owner = pairAndApprove(client, manager, "ZIP owner")
        val other = pairAndApprove(client, manager, "Other session")
        files.register(SharedFileEntry("owned-a", owner.sessionId, "../report.txt"))
        files.register(SharedFileEntry("owned-b", owner.sessionId, "report.txt"))
        files.register(SharedFileEntry("other-session", other.sessionId, "secret.txt"))

        val ticketResponse = client.post("/api/files/zip-ticket") {
            localHeaders()
            bearerAuth(owner.token)
        }
        assertEquals(HttpStatusCode.OK, ticketResponse.status)
        val ticket = json(ticketResponse.bodyAsText())["ticket"]!!.jsonPrimitive.content
        val zipResponse = client.get("/api/files/zip?ticket=$ticket") { localHeaders() }

        assertEquals(HttpStatusCode.OK, zipResponse.status)
        assertEquals(
            "attachment; filename=\"droptab_files.zip\"",
            zipResponse.headers[HttpHeaders.ContentDisposition],
        )
        val contents = readZipEntries(zipResponse.body())
        assertEquals(setOf("report.txt", "report (1).txt"), contents.keys)
        assertArrayEquals("A report".toByteArray(), contents["report.txt"])
        assertArrayEquals("Another report".toByteArray(), contents["report (1).txt"])

        val reusedTicket = client.get("/api/files/zip?ticket=$ticket") { localHeaders() }
        val invalidTicket = client.get("/api/files/zip?ticket=not-a-ticket") { localHeaders() }
        assertEquals(HttpStatusCode.Unauthorized, reusedTicket.status)
        assertEquals(HttpStatusCode.Unauthorized, invalidTicket.status)
    }

    @Test
    fun expiredAndRevokedTokensAreUnauthorized() = testApplication {
        val clock = MutableClock()
        val manager = newManager(clock = clock, idleTimeoutMillis = 1_000)
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }

        val expired = pairAndApprove(client, manager)
        clock.advance(1_001)
        val expiredResponse = client.get("/api/session/me") {
            localHeaders()
            bearerAuth(expired.token)
        }
        assertEquals(HttpStatusCode.Unauthorized, expiredResponse.status)

        val revoked = pairAndApprove(client, manager)
        assertTrue(manager.revokeSession(revoked.sessionId))
        val revokedResponse = client.get("/api/session/me") {
            localHeaders()
            bearerAuth(revoked.token)
        }
        assertEquals(HttpStatusCode.Unauthorized, revokedResponse.status)
    }

    @Test
    fun wrongPinAttemptsLockPinAndReturnTooManyRequests() = testApplication {
        val manager = newManager()
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }
        val correctPin = manager.generatePin()

        repeat(SessionManager.DEFAULT_MAX_FAILED_PIN_ATTEMPTS - 1) {
            val response = postPairRequest(client, "wrong-pin")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
        val lockedResponse = postPairRequest(client, "wrong-pin")
        val correctWhileLocked = postPairRequest(client, correctPin)

        assertEquals(HttpStatusCode.TooManyRequests, lockedResponse.status)
        assertEquals(HttpStatusCode.TooManyRequests, correctWhileLocked.status)
    }

    @Test
    fun validPinDoesNotAuthorizeAnythingBeforePhoneApproval() = testApplication {
        val manager = newManager()
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }
        val requestId = startPairing(client, manager)
        val stateBeforeApproval = client.get("/api/pair/status/$requestId") {
            localHeaders()
        }
        val me = client.get("/api/session/me") { localHeaders() }
        val ticket = client.post("/api/ws-ticket") { localHeaders() }
        val file = client.get("/api/files/anything") { localHeaders() }

        assertEquals(PairRequestState.PENDING_APPROVAL.name, json(stateBeforeApproval.bodyAsText())["state"]!!.jsonPrimitive.content)
        assertNull(json(stateBeforeApproval.bodyAsText())["token"])
        assertEquals(HttpStatusCode.Unauthorized, me.status)
        assertEquals(HttpStatusCode.Unauthorized, ticket.status)
        assertEquals(HttpStatusCode.Unauthorized, file.status)
        assertTrue(manager.approve(requestId))
    }

    @Test
    fun oneApprovedSessionCannotReadAnotherSessionsFile() = testApplication {
        val manager = newManager()
        val files = SharedFileRegistry()
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST), files) }

        val sessionA = pairAndApprove(client, manager, "Browser A")
        val sessionB = pairAndApprove(client, manager, "Browser B")
        files.register(SharedFileEntry(fileId = "owned-by-b", sessionId = sessionB.sessionId))

        val response = client.get("/api/files/owned-by-b") {
            localHeaders()
            bearerAuth(sessionA.token)
        }

        assertEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun hostAndOriginAreValidatedForHttpAndWebSocketRequests() = testApplication {
        val manager = newManager()
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }
        val credentials = pairAndApprove(client, manager)
        val wsClient = createClient { install(WebSockets) }

        val fakeHost = client.get("/api/session/me") {
            localHeaders(host = "192.0.2.1:8080")
            bearerAuth(credentials.token)
        }
        val fakeOrigin = client.get("/api/session/me") {
            localHeaders(origin = "http://attacker.example")
            bearerAuth(credentials.token)
        }
        assertEquals(HttpStatusCode.Forbidden, fakeHost.status)
        assertEquals(HttpStatusCode.Forbidden, fakeOrigin.status)

        val ticket = getWebSocketTicket(client, credentials.token)
        val badOriginFailure = runCatching {
            wsClient.webSocket(
                urlString = "/ws?ticket=$ticket",
                request = { localHeaders(origin = "http://attacker.example") },
            ) { }
        }.exceptionOrNull()
        assertNotNull(badOriginFailure, "WebSocket upgrade with a foreign Origin must fail")

        val anotherTicket = getWebSocketTicket(client, credentials.token)
        val badHostFailure = runCatching {
            wsClient.webSocket(
                urlString = "/ws?ticket=$anotherTicket",
                request = { localHeaders(host = "192.0.2.1:8080") },
            ) { }
        }.exceptionOrNull()
        assertNotNull(badHostFailure, "WebSocket upgrade with a foreign Host must fail")

        val missingOriginFailure = runCatching {
            wsClient.webSocket(
                urlString = "/ws?ticket=$anotherTicket",
                request = { localHeaders(origin = null) },
            ) { }
        }.exceptionOrNull()
        assertNotNull(missingOriginFailure, "WebSocket upgrade without Origin must fail")
    }

    @Test
    fun webSocketTicketCanOnlyBeConsumedOnce() = testApplication {
        val manager = newManager()
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }
        val credentials = pairAndApprove(client, manager)
        val wsClient = createClient { install(WebSockets) }
        val ticket = getWebSocketTicket(client, credentials.token)
        var firstConnectionOpened = false

        wsClient.webSocket(
            urlString = "/ws?ticket=$ticket",
            request = { localHeaders() },
        ) {
            firstConnectionOpened = true
        }
        assertTrue(firstConnectionOpened)

        var duplicateClosed = false
        wsClient.webSocket(
            urlString = "/ws?ticket=$ticket",
            request = { localHeaders() },
        ) {
            duplicateClosed = withTimeoutOrNull(2_000) {
                incoming.receiveCatching().let { it.isClosed || it.getOrNull() is Frame.Close }
            } ?: false
        }
        assertTrue(duplicateClosed, "A reused ticket must be rejected by closing the socket")
    }

    @Test
    fun happyPathRevocationClosesSocketAndInvalidatesBearerToken() = testApplication {
        val manager = newManager()
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }
        val credentials = pairAndApprove(client, manager)
        val wsClient = createClient { install(WebSockets) }
        val ticket = getWebSocketTicket(client, credentials.token)
        var socketClosed = false

        wsClient.webSocket(
            urlString = "/ws?ticket=$ticket",
            request = { localHeaders() },
        ) {
            assertTrue(manager.revokeSession(credentials.sessionId))
            val revokedFrame = withTimeout(2_000) { incoming.receive() } as Frame.Text
            assertEquals("session_revoked", json(revokedFrame.data.decodeToString())["type"]!!.jsonPrimitive.content)
            socketClosed = withTimeout(2_000) {
                incoming.receiveCatching().let { it.isClosed || it.getOrNull() is Frame.Close }
            }
        }

        assertTrue(socketClosed)
        val afterRevocation = client.get("/api/session/me") {
            localHeaders()
            bearerAuth(credentials.token)
        }
        assertEquals(HttpStatusCode.Unauthorized, afterRevocation.status)
    }

    @Test
    fun webSocketBridgesTextBothWaysAndClosesWhenSessionIsRevoked() = testApplication {
        val manager = newManager()
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }
        val credentials = pairAndApprove(client, manager)
        val wsClient = createClient { install(WebSockets) }
        val ticket = getWebSocketTicket(client, credentials.token)
        val browserText = "https://example.test/drop?value=1"
        val eventScope = CoroutineScope(Dispatchers.Unconfined)
        val browserEvent = CompletableDeferred<SessionEvent>()
        val eventJob = eventScope.launch {
            manager.events.collect { event ->
                if (event is SessionEvent.TextShared &&
                    event.sessionId == credentials.sessionId &&
                    event.source == TextMessageSource.BROWSER
                ) {
                    browserEvent.complete(event)
                }
            }
        }
        var revocationFrameReceived = false
        var socketClosed = false

        try {
            wsClient.webSocket(
                urlString = "/ws?ticket=$ticket",
                request = { localHeaders() },
            ) {
                send(Frame.Text("""{"type":"text","text":"$browserText"}"""))
                val received = withTimeout(2_000) { browserEvent.await() }
                assertEquals(browserText, (received as SessionEvent.TextShared).text)

                assertTrue(manager.sendTextToSession(credentials.sessionId, "Phone reply"))
                val phoneFrame = withTimeout(2_000) { incoming.receive() } as Frame.Text
                val phoneJson = json(phoneFrame.data.decodeToString())
                assertEquals("text", phoneJson["type"]!!.jsonPrimitive.content)
                assertEquals("Phone reply", phoneJson["text"]!!.jsonPrimitive.content)

                assertTrue(manager.revokeSession(credentials.sessionId))
                val revokedFrame = withTimeout(2_000) { incoming.receive() } as Frame.Text
                revocationFrameReceived = json(revokedFrame.data.decodeToString())["type"]!!.jsonPrimitive.content == "session_revoked"
                socketClosed = withTimeout(2_000) {
                    incoming.receiveCatching().let { it.isClosed || it.getOrNull() is Frame.Close }
                }
            }
        } finally {
            eventJob.cancel()
        }

        assertTrue(revocationFrameReceived)
        assertTrue(socketClosed)
    }

    @Test
    fun pinExpiresAndApprovedTokenIsDeliveredOnlyOnce() = testApplication {
        val clock = MutableClock()
        val manager = newManager(clock = clock)
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }
        val pin = manager.generatePin()
        clock.advance(SessionManager.DEFAULT_PIN_TTL_MILLIS)
        val expiredPinResponse = postPairRequest(client, pin)
        assertEquals(HttpStatusCode.Gone, expiredPinResponse.status)

        val requestId = startPairing(client, manager)
        assertTrue(manager.approve(requestId))
        val firstPoll = client.get("/api/pair/status/$requestId") { localHeaders() }
        val firstJson = json(firstPoll.bodyAsText())
        assertEquals(HttpStatusCode.OK, firstPoll.status)
        assertNotNull(firstJson["token"])
        assertTrue(firstJson["tokenDelivered"]!!.jsonPrimitive.content.toBoolean())

        val secondPoll = client.get("/api/pair/status/$requestId") { localHeaders() }
        val secondJson = json(secondPoll.bodyAsText())
        assertNull(secondJson["token"])
        assertTrue(secondJson["tokenDelivered"]!!.jsonPrimitive.content.toBoolean())
    }

    @Test
    fun qrPairTokenExpiresIsSingleUseAndStillRequiresPhoneApproval() = testApplication {
        val clock = MutableClock()
        val manager = newManager(clock = clock)
        application { configureDropTabServer(manager, setOf(ALLOWED_HOST)) }

        val expiredCredentials = manager.generatePairingCredentials()
        clock.advance(SessionManager.DEFAULT_QR_PAIR_TOKEN_TTL_MILLIS)
        val expiredResponse = postQrPairRequest(client, expiredCredentials.qrPairToken)
        assertEquals(HttpStatusCode.Unauthorized, expiredResponse.status)

        val credentials = manager.generatePairingCredentials()
        val pairingResponse = postQrPairRequest(client, credentials.qrPairToken)
        assertEquals(HttpStatusCode.Accepted, pairingResponse.status)
        val requestId = json(pairingResponse.bodyAsText())["requestId"]!!.jsonPrimitive.content
        assertTrue(manager.activeSessions.value.isEmpty())

        val pendingStatus = client.get("/api/pair/status/$requestId") { localHeaders() }
        assertEquals(PairRequestState.PENDING_APPROVAL.name, json(pendingStatus.bodyAsText())["state"]!!.jsonPrimitive.content)
        val replayResponse = postQrPairRequest(client, credentials.qrPairToken)
        assertEquals(HttpStatusCode.Unauthorized, replayResponse.status)

        assertTrue(manager.approve(requestId))
        val approvedStatus = client.get("/api/pair/status/$requestId") { localHeaders() }
        assertNotNull(json(approvedStatus.bodyAsText())["token"])
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun backgroundCleanupExpiresIdleSessionsWithoutARequest() = runTest {
        val clock = MutableClock()
        val manager = SessionManager(
            idleTimeoutMillis = 100,
            nowMillis = clock::now,
            scope = this,
            cleanupIntervalMillis = 10,
        )
        managers += manager
        val pin = manager.generatePin()
        val pairing = manager.requestPair(pin, "Scheduler test")
        val requestId = requireNotNull(pairing.requestId)
        assertTrue(manager.approve(requestId))
        val token = requireNotNull(manager.pairRequestStatus(requestId)?.token)
        assertEquals(1, manager.activeSessions.value.size)

        clock.advance(100)
        advanceTimeBy(10)
        runCurrent()

        assertTrue(manager.activeSessions.value.isEmpty())
        assertNull(manager.authenticate(token))
        manager.close()
    }

    private fun newManager(
        clock: MutableClock? = null,
        idleTimeoutMillis: Long = SessionManager.DEFAULT_IDLE_TIMEOUT_MILLIS,
    ): SessionManager = SessionManager(
        idleTimeoutMillis = idleTimeoutMillis,
        nowMillis = clock?.let { it::now } ?: System::currentTimeMillis,
    ).also(managers::add)

    private suspend fun startPairing(client: HttpClient, manager: SessionManager, label: String = "Browser"): String {
        val pin = manager.generatePin()
        val response = client.post("/api/pair/request") {
            localHeaders()
            contentType(ContentType.Application.Json)
            setBody("""{"pin":"$pin","clientLabel":"$label"}""")
        }
        assertEquals(HttpStatusCode.Accepted, response.status)
        return json(response.bodyAsText())["requestId"]!!.jsonPrimitive.content
    }

    private suspend fun pairAndApprove(
        client: HttpClient,
        manager: SessionManager,
        label: String = "Test browser",
    ): Credentials {
        val requestId = startPairing(client, manager, label)
        assertTrue(manager.approve(requestId))
        val response = client.get("/api/pair/status/$requestId") { localHeaders() }
        assertEquals(HttpStatusCode.OK, response.status)
        val body = json(response.bodyAsText())
        return Credentials(
            sessionId = body["sessionId"]!!.jsonPrimitive.content,
            token = body["token"]!!.jsonPrimitive.content,
        )
    }

    private suspend fun getWebSocketTicket(client: HttpClient, token: String): String {
        val response = client.post("/api/ws-ticket") {
            localHeaders()
            bearerAuth(token)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        return json(response.bodyAsText())["ticket"]!!.jsonPrimitive.content
    }

    private suspend fun postPairRequest(client: HttpClient, pin: String) = client.post("/api/pair/request") {
        localHeaders()
        contentType(ContentType.Application.Json)
        setBody("""{"pin":"$pin","clientLabel":"Security test"}""")
    }

    private suspend fun postQrPairRequest(client: HttpClient, token: String) = client.post("/api/pair/request") {
        localHeaders()
        contentType(ContentType.Application.Json)
        setBody("""{"qrPairToken":"$token","clientLabel":"QR browser"}""")
    }

    private fun HttpRequestBuilder.localHeaders(
        host: String = ALLOWED_HOST,
        origin: String? = ALLOWED_ORIGIN,
    ) {
        header(HttpHeaders.Host, host)
        if (origin != null) header("Origin", origin)
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun readZipEntries(bytes: ByteArray): Map<String, ByteArray> = buildMap {
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                put(entry.name, zip.readBytes())
                zip.closeEntry()
            }
        }
    }

    private class InMemoryZipStorage(
        private val files: Map<String, Pair<String, ByteArray>>,
    ) : TransferStorage {
        override suspend fun createPendingFile(displayName: String): PendingTransferFile =
            error("Uploads are not used by this ZIP test")

        override suspend fun openOutputStream(fileId: String): OutputStream =
            error("Uploads are not used by this ZIP test")

        override suspend fun publishPendingFile(fileId: String) = Unit

        override suspend fun deletePendingFile(fileId: String) = Unit

        override suspend fun describeFile(fileId: String): StoredTransferFile? = files[fileId]?.let { (name, bytes) ->
            StoredTransferFile(fileId, name, bytes.size.toLong())
        }

        override suspend fun openInputStream(fileId: String) = files[fileId]?.second?.let(::ByteArrayInputStream)
    }

    private data class Credentials(val sessionId: String, val token: String)

    private class MutableClock(var currentTimeMillis: Long = 1_000) {
        fun now(): Long = currentTimeMillis
        fun advance(millis: Long) {
            currentTimeMillis += millis
        }
    }

    companion object {
        private const val ALLOWED_HOST = "127.0.0.1:8080"
        private const val ALLOWED_ORIGIN = "http://127.0.0.1:8080"
        private const val MDNS_HOST = "droptab.local:8080"
        private const val MDNS_ORIGIN = "http://droptab.local:8080"
    }
}
