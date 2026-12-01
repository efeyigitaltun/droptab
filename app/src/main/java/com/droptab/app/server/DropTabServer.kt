package com.droptab.app.server

import com.droptab.app.session.ActiveSession
import com.droptab.app.session.PairRequestOutcome
import com.droptab.app.session.SessionEvent
import com.droptab.app.session.SessionManager
import com.droptab.app.session.SharedFileEntry
import com.droptab.app.session.SharedFileRegistry
import com.droptab.app.session.TextMessageSource
import com.droptab.app.storage.FilenameSanitizer
import com.droptab.app.storage.IncomingFileWriter
import com.droptab.app.storage.InvalidTransferException
import com.droptab.app.storage.RelativePathSanitizer
import com.droptab.app.storage.StreamingTransfer
import com.droptab.app.storage.TransferDirection
import com.droptab.app.storage.TransferProgressTracker
import com.droptab.app.storage.TransferStorage
import com.droptab.app.storage.TransferValidationException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.send
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Embedded CIO server for trusted local networks only. Traffic is unencrypted plain
 * HTTP; do not expose this server to untrusted networks.
 */
class DropTabServer(
    private val port: Int,
    private val allowedHostPorts: Set<String>,
    private val bindHost: String = "0.0.0.0",
    private val sessionManager: SessionManager = SessionManager(),
    private val sharedFiles: SharedFileRegistry = SharedFileRegistry(),
    private val incomingFileWriter: IncomingFileWriter? = null,
    private val transferStorage: TransferStorage? = null,
    private val transferProgressTracker: TransferProgressTracker = TransferProgressTracker(),
    private val webAssetProvider: WebAssetProvider = WebAssetProvider { null },
    private val isProEntitled: () -> Boolean = { false },
) {
    private var stopServer: ((Long, Long) -> Unit)? = null
    private val acceptingRequests = AtomicBoolean(true)

    val transferProgress get() = transferProgressTracker.progress

    fun cancelTransfer(transferId: String): Boolean =
        transferProgressTracker.cancelTransfer(transferId)

    @Synchronized
    fun start(wait: Boolean = false): DropTabServer {
        check(stopServer == null) { "DropTabServer is already running" }
        require(port in 1..65535) { "Port must be between 1 and 65535" }
        val server = embeddedServer(CIO, host = bindHost, port = port) {
            configureDropTabServer(
                sessionManager = sessionManager,
                allowedHostPorts = allowedHostPorts,
                sharedFiles = sharedFiles,
                incomingFileWriter = incomingFileWriter,
                transferStorage = transferStorage,
                transferProgressTracker = transferProgressTracker,
                webAssetProvider = webAssetProvider,
                isAcceptingRequests = acceptingRequests::get,
                isProEntitled = isProEntitled,
            )
        }
        server.start(wait = wait)
        stopServer = { gracePeriod, timeout -> server.stop(gracePeriod, timeout) }
        return this
    }

    /** Rejects new HTTP/WebSocket requests before the embedded engine is shut down. */
    fun stopAccepting() {
        acceptingRequests.set(false)
    }

    fun cancelActiveTransfers() {
        transferProgressTracker.cancelAllTransfers()
    }

    /** Stops accepting work, cancels active streams, and invalidates every session/socket. */
    @Synchronized
    fun stop(gracePeriodMillis: Long = 0, timeoutMillis: Long = 1_000) {
        stopAccepting()
        cancelActiveTransfers()
        sessionManager.invalidateAll()
        try {
            stopServer?.invoke(gracePeriodMillis, timeoutMillis)
        } finally {
            stopServer = null
            sessionManager.close()
            sharedFiles.clear()
        }
    }
}

/** Installs the security filters and minimal pairing/session/file/WebSocket routes. */
fun Application.configureDropTabServer(
    sessionManager: SessionManager,
    allowedHostPorts: Set<String>,
    sharedFiles: SharedFileRegistry = SharedFileRegistry(),
    incomingFileWriter: IncomingFileWriter? = null,
    transferStorage: TransferStorage? = null,
    transferProgressTracker: TransferProgressTracker = TransferProgressTracker(),
    webAssetProvider: WebAssetProvider = WebAssetProvider { null },
    isAcceptingRequests: () -> Boolean = { true },
    isProEntitled: () -> Boolean = { false },
) {
    require(allowedHostPorts.isNotEmpty()) { "At least one allowed local IP:port is required" }
    allowedHostPorts.forEach(::requireAllowedHostPort)
    val normalizedHostPorts = allowedHostPorts.map(String::lowercase).toSet()

    install(ContentNegotiation) {
        json(Json {
            ignoreUnknownKeys = true
            explicitNulls = false
        })
    }
    install(WebSockets)

    intercept(ApplicationCallPipeline.Call) {
        if (!isAcceptingRequests()) {
            call.respond(HttpStatusCode.ServiceUnavailable, ApiError("The server is stopping"))
            finish()
        } else {
        val headers = call.request.headers
        val hostValues = headers.getAll(HttpHeaders.Host).orEmpty()
        val originValues = headers.getAll("Origin").orEmpty()
        val isWebSocketUpgrade = headers["Upgrade"].equals("websocket", ignoreCase = true) ||
            headers[HttpHeaders.Connection]
                ?.split(',')
                ?.any { it.trim().equals("upgrade", ignoreCase = true) } == true
        val hostAllowed = hostValues.size == 1 &&
            hostValues.single().lowercase() in normalizedHostPorts
        val originAllowed = when {
            originValues.isEmpty() -> !isWebSocketUpgrade
            originValues.size != 1 -> false
            else -> normalizedHostPorts.any { allowed ->
                originValues.single().equals("http://$allowed", ignoreCase = true)
            }
        }

        if (!hostAllowed || !originAllowed) {
            call.respond(HttpStatusCode.Forbidden, ApiError("Host or Origin is not allowed"))
            finish()
        }
        }
    }

    routing {
        get("/") {
            call.respondWebAsset(webAssetProvider, "index.html", "text/html; charset=utf-8")
        }
        get("/styles.css") {
            call.respondWebAsset(webAssetProvider, "styles.css", "text/css; charset=utf-8")
        }
        get("/app.js") {
            call.respondWebAsset(webAssetProvider, "app.js", "text/javascript; charset=utf-8")
        }

        post("/api/pair/request") {
            val request = try {
                call.receive<PairRequestBody>()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: BadRequestException) {
                call.respond(HttpStatusCode.BadRequest, ApiError("Invalid pairing request"))
                return@post
            } catch (_: ContentTransformationException) {
                call.respond(HttpStatusCode.BadRequest, ApiError("Invalid pairing request"))
                return@post
            } catch (_: Exception) {
                call.respond(HttpStatusCode.BadRequest, ApiError("Invalid pairing request"))
                return@post
            }

            val result = when {
                request.qrPairToken != null && request.pin == null ->
                    sessionManager.requestPairWithQrToken(request.qrPairToken, request.clientLabel)
                request.pin != null && request.qrPairToken == null ->
                    sessionManager.requestPair(request.pin, request.clientLabel)
                else -> {
                    call.respond(HttpStatusCode.BadRequest, ApiError("Specify exactly one pairing credential"))
                    return@post
                }
            }
            when (result.outcome) {
                PairRequestOutcome.PENDING_APPROVAL -> call.respond(
                    HttpStatusCode.Accepted,
                    PairRequestResponse(
                        requestId = requireNotNull(result.requestId),
                        state = PairRequestOutcome.PENDING_APPROVAL.name,
                    ),
                )
                PairRequestOutcome.INVALID_PIN -> call.respond(HttpStatusCode.Unauthorized, ApiError("Invalid PIN"))
                PairRequestOutcome.RATE_LIMITED -> call.respond(HttpStatusCode.TooManyRequests, ApiError("PIN attempts are locked"))
                PairRequestOutcome.PIN_EXPIRED -> call.respond(HttpStatusCode.Gone, ApiError("PIN has expired"))
                PairRequestOutcome.INVALID_QR_PAIR_TOKEN -> call.respond(HttpStatusCode.Unauthorized, ApiError("Invalid or expired QR pairing token"))
            }
        }

        get("/api/pair/status/{requestId}") {
            val requestId = call.parameters["requestId"]
            val result = requestId?.let(sessionManager::pairRequestStatus)
            if (result == null) {
                call.respond(HttpStatusCode.NotFound, ApiError("Pair request not found"))
            } else {
                call.respond(
                    PairStatusResponse(
                        state = result.state.name,
                        sessionId = result.sessionId,
                        token = result.token,
                        tokenDelivered = result.tokenDelivered,
                    ),
                )
            }
        }

        post("/api/pair/cancel/{requestId}") {
            val requestId = call.parameters["requestId"]
            if (requestId != null && sessionManager.reject(requestId)) {
                call.respond(HttpStatusCode.NoContent)
            } else {
                call.respond(HttpStatusCode.NotFound, ApiError("Pair request is no longer pending"))
            }
        }

        get("/api/entitlement") {
            if (call.requireSession(sessionManager) == null) return@get
            call.respond(EntitlementResponse(isPro = isProEntitled()))
        }

        post("/api/ws-ticket") {
            val session = call.requireSession(sessionManager) ?: return@post
            val ticket = sessionManager.issueWebSocketTicket(session.sessionId)
            if (ticket == null) {
                call.respond(HttpStatusCode.Unauthorized)
            } else {
                call.respond(
                    WebSocketTicketResponse(
                        ticket = ticket,
                        expiresInMillis = sessionManager.webSocketTicketTtlMillis,
                    ),
                )
            }
        }

        get("/api/session/me") {
            val session = call.requireSession(sessionManager) ?: return@get
            call.respond(SessionResponse(session.sessionId, session.clientLabel))
        }

        post("/api/files/upload") {
            val session = call.requireSession(sessionManager) ?: return@post
            val writer = incomingFileWriter
            if (writer == null) {
                call.respond(HttpStatusCode.ServiceUnavailable, ApiError("Upload storage is unavailable"))
                return@post
            }

            val lengthHeaders = call.request.headers.getAll(HttpHeaders.ContentLength).orEmpty()
            val contentLength = lengthHeaders.singleOrNull()?.trim()?.toLongOrNull()
            if (contentLength == null || contentLength <= 0L) {
                call.respond(HttpStatusCode.BadRequest, ApiError("A positive Content-Length is required"))
                return@post
            }
            val contentType = call.request.header(HttpHeaders.ContentType)
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
            if (contentType == null || !contentType.contains('/') || contentType.startsWith("multipart/")) {
                call.respond(HttpStatusCode.UnsupportedMediaType, ApiError("A binary file Content-Type is required"))
                return@post
            }

            val encodedName = call.request.header("X-File-Name")
            if (encodedName.isNullOrBlank()) {
                call.respond(HttpStatusCode.BadRequest, ApiError("X-File-Name is required"))
                return@post
            }
            val fileName = try {
                URLDecoder.decode(encodedName, StandardCharsets.UTF_8)
            } catch (_: IllegalArgumentException) {
                call.respond(HttpStatusCode.BadRequest, ApiError("X-File-Name is not URL-encoded correctly"))
                return@post
            }
            val encodedRelativeFilePath = call.request.header("X-File-Path")
            val relativePath = if (encodedRelativeFilePath == null) {
                null
            } else {
                if (!isProEntitled()) {
                    call.respond(HttpStatusCode.PaymentRequired, ApiError("Pro entitlement is required for folder transfers"))
                    return@post
                }
                val decodedPath = try {
                    URLDecoder.decode(encodedRelativeFilePath, StandardCharsets.UTF_8)
                } catch (_: IllegalArgumentException) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("X-File-Path is not URL-encoded correctly"))
                    return@post
                }
                val pathLeaf = decodedPath.substringAfterLast('/').substringAfterLast('\\')
                if (FilenameSanitizer().sanitize(pathLeaf) != FilenameSanitizer().sanitize(fileName)) {
                    call.respond(HttpStatusCode.BadRequest, ApiError("X-File-Path must end with X-File-Name"))
                    return@post
                }
                RelativePathSanitizer.sanitizeParentPath(decodedPath) ?: run {
                    call.respond(HttpStatusCode.BadRequest, ApiError("X-File-Path is invalid"))
                    return@post
                }
            }
            val expectedHash = call.request.header("X-File-Sha256")
            if (expectedHash != null && !StreamingTransfer.SHA256_PATTERN.matches(expectedHash)) {
                call.respond(HttpStatusCode.BadRequest, ApiError("X-File-Sha256 must be a SHA-256 hex digest"))
                return@post
            }

            val safeName = FilenameSanitizer().sanitize(fileName)
            val transferId = UUID.randomUUID().toString()
            transferProgressTracker.begin(
                transferId = transferId,
                direction = TransferDirection.UPLOAD,
                fileName = safeName,
                totalBytes = contentLength,
                job = currentCoroutineContext().job,
            )
            try {
                val result = writer.write(
                    source = call.receiveChannel(),
                    requestedName = fileName,
                    expectedLength = contentLength,
                    expectedSha256 = expectedHash,
                    relativePath = relativePath,
                    onProgress = { bytes -> transferProgressTracker.update(transferId, bytes) },
                )
                transferProgressTracker.complete(transferId)
                call.respond(
                    UploadResponse(
                        transferId = transferId,
                        fileName = result.fileName,
                        bytesTransferred = result.bytesTransferred,
                        sha256 = result.sha256,
                    ),
                )
            } catch (cancelled: CancellationException) {
                transferProgressTracker.cancel(transferId)
                throw cancelled
            } catch (mismatch: TransferValidationException) {
                transferProgressTracker.fail(transferId, "Dosya bütünlük doğrulaması başarısız")
                call.respond(UNPROCESSABLE_ENTITY, ApiError(mismatch.message ?: "File integrity check failed"))
            } catch (invalid: InvalidTransferException) {
                transferProgressTracker.fail(transferId, "Geçersiz dosya aktarımı")
                call.respond(HttpStatusCode.BadRequest, ApiError(invalid.message ?: "Invalid transfer"))
            } catch (diskOrStorageFailure: IOException) {
                transferProgressTracker.fail(transferId, "Disk dolu veya I/O hatası (HTTP 507)")
                call.respond(INSUFFICIENT_STORAGE, ApiError("The incoming file could not be stored"))
            } catch (failure: Exception) {
                transferProgressTracker.fail(transferId, "Aktarım sırasında beklenmeyen hata")
                call.respond(HttpStatusCode.InternalServerError, ApiError("The upload failed"))
            }
        }

        get("/api/files") {
            val session = call.requireSession(sessionManager) ?: return@get
            val files = sharedFiles.listForSession(session.sessionId).map { entry ->
                val stored = if (entry.displayName == null || entry.sizeBytes == null) {
                    runCatching { transferStorage?.describeFile(entry.fileId) }.getOrNull()
                } else {
                    null
                }
                val safeName = FilenameSanitizer().sanitize(entry.displayName ?: stored?.displayName ?: entry.fileId)
                val safeDirectory = RelativePathSanitizer.sanitizeDirectoryPath(entry.relativePath)
                SharedFileResponse(
                    fileId = entry.fileId,
                    fileName = safeDirectory?.takeIf(String::isNotBlank)?.let { "$it/$safeName" } ?: safeName,
                    bytes = entry.sizeBytes ?: stored?.sizeBytes ?: 0L,
                    sha256 = entry.sha256 ?: stored?.sha256,
                )
            }
            call.respond(SharedFilesResponse(files))
        }

        post("/api/files/zip-ticket") {
            val session = call.requireSession(sessionManager) ?: return@post
            if (!isProEntitled()) {
                call.respond(HttpStatusCode.PaymentRequired, ApiError("Pro entitlement is required"))
                return@post
            }
            val ticket = sessionManager.issueDownloadTicket(session.sessionId, SPECIAL_ZIP_FILE_ID)
            if (ticket == null) {
                call.respond(HttpStatusCode.Unauthorized)
            } else {
                call.respond(DownloadTicketResponse(ticket, sessionManager.downloadTicketTtlMillis))
            }
        }

        get("/api/files/zip") {
            if (!isProEntitled()) {
                call.respond(HttpStatusCode.PaymentRequired, ApiError("Pro entitlement is required"))
                return@get
            }
            val ticket = call.request.queryParameters["ticket"]
            val session = ticket?.let { sessionManager.consumeDownloadTicket(it, SPECIAL_ZIP_FILE_ID) }
            if (session == null) {
                call.respond(HttpStatusCode.Unauthorized)
                return@get
            }
            val storage = transferStorage
            if (storage == null) {
                call.respond(HttpStatusCode.ServiceUnavailable, ApiError("Download storage is unavailable"))
                return@get
            }
            val members = mutableListOf<Pair<String, SharedFileEntry>>()
            val usedNames = mutableSetOf<String>()
            for (entry in sharedFiles.listForSession(session.sessionId)) {
                val stored = if (entry.displayName == null) {
                    runCatching { storage.describeFile(entry.fileId) }.getOrNull()
                } else {
                    null
                }
                val memberName = entry.zipMemberName(
                    fallbackName = entry.displayName ?: stored?.displayName ?: entry.fileId,
                    usedNames = usedNames,
                )
                members += memberName to entry
            }

            call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"droptab_files.zip\"")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondOutputStream(
                contentType = ContentType.parse("application/zip"),
                status = HttpStatusCode.OK,
            ) {
                ZipOutputStream(this).use { zip ->
                    val buffer = ByteArray(ZIP_STREAM_BUFFER_SIZE)
                    for ((memberName, entry) in members) {
                        val input = storage.openInputStream(entry.fileId) ?: continue
                        input.use { source ->
                            zip.putNextEntry(ZipEntry(memberName))
                            while (true) {
                                val count = source.read(buffer, 0, buffer.size)
                                if (count < 0) break
                                zip.write(buffer, 0, count)
                            }
                            zip.closeEntry()
                        }
                    }
                    zip.finish()
                }
            }
        }

        post("/api/files/{fileId}/download-ticket") {
            val session = call.requireSession(sessionManager) ?: return@post
            val fileId = call.parameters["fileId"]
            val entry = fileId?.let(sharedFiles::find)
            when {
                entry == null -> call.respond(HttpStatusCode.NotFound, ApiError("File not found"))
                entry.fileId == SPECIAL_ZIP_FILE_ID ->
                    call.respond(HttpStatusCode.NotFound, ApiError("File not found"))
                entry.sessionId != session.sessionId -> call.respond(HttpStatusCode.Forbidden)
                else -> {
                    val ticket = sessionManager.issueDownloadTicket(session.sessionId, entry.fileId)
                    if (ticket == null) {
                        call.respond(HttpStatusCode.Unauthorized)
                    } else {
                        call.respond(
                            DownloadTicketResponse(ticket, sessionManager.downloadTicketTtlMillis),
                        )
                    }
                }
            }
        }

        get("/api/files/{fileId}") {
            val fileId = call.parameters["fileId"]
            val bearerSession = call.findSession(sessionManager)
            val ticket = call.request.queryParameters["ticket"]
            val session = bearerSession ?: ticket?.let {
                sessionManager.consumeDownloadTicket(it, fileId.orEmpty())
            }
            if (session == null) {
                call.respond(HttpStatusCode.Unauthorized)
                return@get
            }
            val entry = fileId?.let(sharedFiles::find)
            when {
                entry == null -> call.respond(HttpStatusCode.NotFound, ApiError("File not found"))
                entry.sessionId != session.sessionId -> call.respond(HttpStatusCode.Forbidden)
                transferStorage == null -> call.respond(HttpStatusCode.ServiceUnavailable, ApiError("Download storage is unavailable"))
                else -> {
                    val storage = transferStorage
                    val stored = if (entry.displayName == null || entry.sizeBytes == null || entry.mimeType == null) {
                        runCatching { storage.describeFile(entry.fileId) }.getOrNull()
                    } else {
                        null
                    }
                    if (stored == null && (entry.displayName == null || entry.sizeBytes == null)) {
                        call.respond(HttpStatusCode.NotFound, ApiError("File content is unavailable"))
                        return@get
                    }
                    val fileName = FilenameSanitizer().sanitize(entry.displayName ?: stored?.displayName ?: entry.fileId)
                    val size = entry.sizeBytes ?: stored?.sizeBytes ?: 0L
                    val sha256 = entry.sha256 ?: stored?.sha256
                    val input = storage.openInputStream(entry.fileId)
                    if (input == null) {
                        call.respond(HttpStatusCode.NotFound, ApiError("File content is unavailable"))
                        return@get
                    }
                    val transferId = UUID.randomUUID().toString()
                    transferProgressTracker.begin(
                        transferId = transferId,
                        direction = TransferDirection.DOWNLOAD,
                        fileName = fileName,
                        totalBytes = size,
                        job = currentCoroutineContext().job,
                    )
                    call.response.header(HttpHeaders.ContentLength, size.toString())
                    call.response.header(HttpHeaders.ContentDisposition, contentDisposition(fileName))
                    call.response.header("Accept-Ranges", "none")
                    call.response.header("X-Content-Type-Options", "nosniff")
                    if (sha256 != null && StreamingTransfer.SHA256_PATTERN.matches(sha256)) {
                        call.response.header("X-File-Sha256", sha256.lowercase())
                    }
                    val responseType = runCatching { ContentType.parse(entry.mimeType ?: stored?.mimeType ?: "application/octet-stream") }
                        .getOrDefault(ContentType.Application.OctetStream)
                    try {
                        call.respondOutputStream(contentType = responseType, status = HttpStatusCode.OK) {
                            input.use { source ->
                                val sent = StreamingTransfer.send(source, this) { bytes ->
                                    transferProgressTracker.update(transferId, bytes)
                                }
                                if (sent != size) throw IOException("Stored file length changed during download")
                            }
                        }
                        transferProgressTracker.complete(transferId)
                    } catch (cancelled: CancellationException) {
                        transferProgressTracker.fail(transferId, "İstemci bağlantıyı kapattı")
                        throw cancelled
                    } catch (failure: IOException) {
                        transferProgressTracker.fail(transferId, failure.toTransferErrorReason())
                        throw failure
                    }
                }
            }
        }

        webSocket("/ws") {
            val ticket = call.request.queryParameters["ticket"]
            val session = ticket?.let(sessionManager::consumeWebSocketTicket)
            if (session == null) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Invalid or expired WebSocket ticket"))
                return@webSocket
            }

            val socket = this
            val registration = sessionManager.registerConnection(session.sessionId) {
                socket.launch {
                    runCatching {
                        socket.send(Frame.Text(webSocketJson.encodeToString(WebSocketMessage("session_revoked"))))
                    }
                    socket.close(CloseReason(CloseReason.Codes.NORMAL, "Session revoked or server stopped"))
                }
            }
            if (registration == null) {
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Session is no longer active"))
                return@webSocket
            }

            val fileEvents = socket.launch {
                sharedFiles.entriesState
                    .map { entries -> entries.filter { it.sessionId == session.sessionId } }
                    .distinctUntilChanged()
                    .drop(1)
                    .collect {
                        socket.send(Frame.Text(webSocketJson.encodeToString(WebSocketMessage("files_updated"))))
                    }
            }
            val sessionEvents = socket.launch {
                sessionManager.events.collect { event ->
                    if (event is SessionEvent.TextShared &&
                        event.sessionId == session.sessionId &&
                        event.source == TextMessageSource.PHONE
                    ) {
                        socket.send(
                            Frame.Text(webSocketJson.encodeToString(WebSocketMessage(type = "text", text = event.text))),
                        )
                    }
                }
            }

            try {
                for (frame in incoming) {
                    when (frame) {
                        is Frame.Text -> {
                            val message = runCatching {
                                webSocketJson.decodeFromString<WebSocketMessage>(frame.data.decodeToString())
                            }.getOrNull()
                            if (message?.type == "text" && message.text != null) {
                                sessionManager.receiveTextFromBrowser(session.sessionId, message.text)
                            } else {
                                sessionManager.touchSession(session.sessionId)
                            }
                        }
                        is Frame.Close -> break
                        else -> sessionManager.touchSession(session.sessionId)
                    }
                }
            } finally {
                fileEvents.cancel()
                sessionEvents.cancel()
                registration.close()
            }
        }
    }
}

private fun ApplicationCall.findSession(sessionManager: SessionManager): ActiveSession? {
    val authorization = request.header(HttpHeaders.Authorization)
    val token = authorization
        ?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }
        ?.substringAfter(' ')
        ?.takeIf { it.isNotBlank() && !it.any(Char::isWhitespace) }
    return token?.let(sessionManager::authenticate)
}

private suspend fun ApplicationCall.requireSession(sessionManager: SessionManager): ActiveSession? {
    val session = findSession(sessionManager)
    if (session == null) respond(HttpStatusCode.Unauthorized)
    return session
}

private fun SharedFileEntry.zipMemberName(
    fallbackName: String,
    usedNames: MutableSet<String>,
): String {
    val sanitizer = FilenameSanitizer()
    val safeFallbackName = sanitizer.sanitize(fallbackName)
    val relativeDirectory = relativePath?.takeIf(String::isNotBlank)
    val sourcePath = if (relativeDirectory == null) safeFallbackName else "$relativeDirectory/$safeFallbackName"
    val components = sourcePath
        .split('/', '\\')
        .mapNotNull { component ->
            if (component.isBlank() || component == "." || component == "..") return@mapNotNull null
            val sanitized = sanitizer.sanitize(component.filterNot(Char::isISOControl))
            sanitized.takeIf {
                it.isNotBlank() && it != "." && it != ".." && '/' !in it && '\\' !in it
            }
        }
        .ifEmpty { listOf(sanitizer.sanitize(fileId)) }

    val parentPath = components.dropLast(1).joinToString(separator = "/")
        .let { if (it.isEmpty()) "" else "$it/" }
    val uniqueLeaf = sanitizer.uniqueName(components.last()) { candidate ->
        "$parentPath$candidate" in usedNames
    }
    return "$parentPath$uniqueLeaf".also(usedNames::add)
}


private suspend fun ApplicationCall.respondWebAsset(
    provider: WebAssetProvider,
    path: String,
    contentType: String,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    val stream = runCatching { provider.open(path) }.getOrNull()
    if (stream == null) {
        respond(HttpStatusCode.NotFound, ApiError("Web asset not found"))
        return
    }
    respondOutputStream(
        contentType = ContentType.parse(contentType),
        status = HttpStatusCode.OK,
    ) {
        stream.use { source -> source.copyTo(this, bufferSize = 64 * 1024) }
    }
}

private fun IOException.toTransferErrorReason(): String {
    val clientDisconnectMarkers = listOf(
        "broken pipe",
        "connection reset",
        "connection aborted",
        "connection abort",
        "forcibly closed",
        "closed by peer",
        "socket is closed",
        "socket closed",
    )
    var current: Throwable? = this
    while (current != null) {
        val message = current.message.orEmpty().lowercase()
        if (current is java.nio.channels.ClosedChannelException ||
            clientDisconnectMarkers.any(message::contains)
        ) {
            return "İstemci bağlantıyı kapattı"
        }
        current = current.cause
    }

    val detail = message
        ?.filterNot(Char::isISOControl)
        ?.trim()
        ?.take(72)
        ?.takeIf(String::isNotBlank)
    return detail?.let { "I/O hatası: $it" } ?: "I/O hatası"
}

private fun contentDisposition(fileName: String): String {
    val encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20")
    return "attachment; filename*=UTF-8''$encoded"
}

private const val SPECIAL_ZIP_FILE_ID = "__droptab_pro_zip__"
private const val ZIP_STREAM_BUFFER_SIZE = 64 * 1024

private val INSUFFICIENT_STORAGE = HttpStatusCode(507, "Insufficient Storage")
private val UNPROCESSABLE_ENTITY = HttpStatusCode(422, "Unprocessable Entity")

private fun requireAllowedHostPort(value: String) {
    val separator = value.lastIndexOf(':')
    require(separator > 0) { "Allowed host must be an IP:port pair: $value" }
    val host = value.substring(0, separator)
    val port = value.substring(separator + 1).toIntOrNull()
    require(port != null && port in 1..65535) { "Allowed host must contain a valid port: $value" }

    val ipv4 = host.split('.')
    val isIpv4 = ipv4.size == 4 && ipv4.all { part ->
        part.isNotEmpty() && part.all(Char::isDigit) && part.toIntOrNull()?.let { it in 0..255 } == true
    }
    val isIpv6 = host.startsWith('[') && host.endsWith(']') &&
        host.substring(1, host.length - 1).contains(':') &&
        host.substring(1, host.length - 1).all { it.isDigit() || it.lowercaseChar() in 'a'..'f' || it == ':' || it == '.' }
    val isDropTabLocal = host.equals("droptab.local", ignoreCase = true)
    require(isIpv4 || isIpv6 || isDropTabLocal) {
        "Allowed host must be a local IP address or droptab.local: $value"
    }
}

@Serializable
data class PairRequestBody(
    val pin: String? = null,
    val qrPairToken: String? = null,
    val clientLabel: String,
)

@Serializable
data class PairRequestResponse(
    val requestId: String,
    val state: String,
)

@Serializable
data class PairStatusResponse(
    val state: String,
    val sessionId: String? = null,
    val token: String? = null,
    val tokenDelivered: Boolean = false,
)

@Serializable
data class WebSocketTicketResponse(
    val ticket: String,
    val expiresInMillis: Long,
)

@Serializable
data class DownloadTicketResponse(
    val ticket: String,
    val expiresInMillis: Long,
)

@Serializable
data class EntitlementResponse(val isPro: Boolean)

@Serializable
private data class WebSocketMessage(
    val type: String,
    val text: String? = null,
)

private val webSocketJson = Json { ignoreUnknownKeys = true }

@Serializable
data class SessionResponse(
    val sessionId: String,
    val clientLabel: String,
)

@Serializable
data class UploadResponse(
    val transferId: String,
    val fileName: String,
    val bytesTransferred: Long,
    val sha256: String,
)

@Serializable
data class SharedFilesResponse(val files: List<SharedFileResponse>)

@Serializable
data class SharedFileResponse(
    val fileId: String,
    val fileName: String,
    val bytes: Long,
    val sha256: String? = null,
)

@Serializable
data class ApiError(val error: String)
