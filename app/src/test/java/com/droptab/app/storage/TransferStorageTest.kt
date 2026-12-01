package com.droptab.app.storage

import com.droptab.app.server.configureDropTabServer
import com.droptab.app.session.SessionManager
import com.droptab.app.session.SharedFileEntry
import com.droptab.app.session.SharedFileRegistry
import io.ktor.client.HttpClient
import io.ktor.client.call.body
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
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TransferStorageTest {
    private val managers = mutableListOf<SessionManager>()

    @AfterEach
    fun closeManagers() {
        managers.forEach(SessionManager::close)
        managers.clear()
    }

    @Test
    fun filenameSanitizerRemovesPathsControlsAndResolvesCollisions() {
        val sanitizer = FilenameSanitizer()
        assertEquals("passwd", sanitizer.sanitize("../../etc/passwd"))
        assertEquals("report.txt", sanitizer.sanitize("C:\\temp\\report.txt"))
        assertEquals("safe.txt", sanitizer.sanitize("safe\u0000\u001f.txt"))
        assertEquals("unnamed_file", sanitizer.sanitize("..."))
        assertEquals("bad_name_.txt", sanitizer.sanitize("bad:name?.txt"))

        val names = setOf("photo.txt", "photo (1).txt")
        assertEquals("photo (2).txt", sanitizer.uniqueName("photo.txt", names::contains))

        val shortened = FilenameSanitizer(maxLength = 12).sanitize("very-long-report.txt")
        assertTrue(shortened.length <= 12)
        assertTrue(shortened.endsWith(".txt"))
    }

    @Test
    fun uploadStreamsAndPublishesOnlyAfterLengthAndHashVerification() = testApplication {
        val manager = newManager()
        val storage = FakeTransferStorage()
        val pending = FakePendingTransferStore()
        val registry = SharedFileRegistry()
        val tracker = TransferProgressTracker()
        val writer = IncomingFileWriter(storage, pending)
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST),
                sharedFiles = registry,
                incomingFileWriter = writer,
                transferStorage = storage,
                transferProgressTracker = tracker,
            )
        }
        val credentials = pairAndApprove(client, manager)
        val source = "DropTab streaming upload".toByteArray()
        val digest = sha256(source)

        val response = client.post("/api/files/upload") {
            localHeaders()
            bearerAuth(credentials.token)
            header("X-File-Name", urlEncode("../../incoming/report.txt"))
            header("X-File-Sha256", digest)
            contentType(ContentType.Application.OctetStream)
            setBody(source)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val responseJson = json(response.bodyAsText())
        assertEquals("report.txt", responseJson["fileName"]!!.jsonPrimitive.content)
        assertEquals(source.size.toLong(), responseJson["bytesTransferred"]!!.jsonPrimitive.content.toLong())
        assertEquals(digest, responseJson["sha256"]!!.jsonPrimitive.content)
        val saved = storage.singleFile()
        assertArrayEquals(source, saved.bytes)
        assertFalse(saved.pending)
        assertTrue(pending.records().isEmpty())
        assertEquals(TransferStatus.COMPLETED, tracker.progress.value.single().status)
    }

    @Test
    fun uploadRejectsMissingOrNonPositiveContentLength() = testApplication {
        val manager = newManager()
        val storage = FakeTransferStorage()
        val pending = FakePendingTransferStore()
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST),
                incomingFileWriter = IncomingFileWriter(storage, pending),
                transferStorage = storage,
            )
        }
        val credentials = pairAndApprove(client, manager)

        val response = client.post("/api/files/upload") {
            localHeaders()
            bearerAuth(credentials.token)
            header("X-File-Name", "empty.bin")
            contentType(ContentType.Application.OctetStream)
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertTrue(storage.files.isEmpty())
        assertTrue(pending.records().isEmpty())
    }

    @Test
    fun downloadStreamsExactBytesAndRejectsAnotherSessionsFile() = testApplication {
        val manager = newManager()
        val storage = FakeTransferStorage()
        val registry = SharedFileRegistry()
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST),
                sharedFiles = registry,
                transferStorage = storage,
            )
        }
        val owner = pairAndApprove(client, manager, "Owner")
        val other = pairAndApprove(client, manager, "Other")
        val bytesA = "phone to PC stream".toByteArray()
        val bytesB = "private to other session".toByteArray()
        val hashA = sha256(bytesA)
        storage.addPublished("owned-a", "shared file.txt", bytesA, hashA)
        storage.addPublished("owned-b", "other file.txt", bytesB, sha256(bytesB))
        registry.register(SharedFileEntry("owned-a", owner.sessionId, "shared file.txt", bytesA.size.toLong(), hashA))
        registry.register(SharedFileEntry("owned-b", other.sessionId, "other file.txt", bytesB.size.toLong(), sha256(bytesB)))

        val listing = client.get("/api/files") {
            localHeaders()
            bearerAuth(owner.token)
        }
        assertEquals(HttpStatusCode.OK, listing.status)
        val listedFiles = json(listing.bodyAsText())["files"]!!.jsonArray
        assertEquals(1, listedFiles.size)
        assertEquals("owned-a", listedFiles.single().jsonObject["fileId"]!!.jsonPrimitive.content)

        val download = client.get("/api/files/owned-a") {
            localHeaders()
            bearerAuth(owner.token)
        }
        assertEquals(HttpStatusCode.OK, download.status)
        assertArrayEquals(bytesA, download.body<ByteArray>())
        assertEquals(bytesA.size.toLong(), download.headers[HttpHeaders.ContentLength]!!.toLong())
        assertEquals(hashA, download.headers["X-File-Sha256"])
        assertEquals("none", download.headers["Accept-Ranges"])
        assertEquals("nosniff", download.headers["X-Content-Type-Options"])
        assertTrue(download.headers[HttpHeaders.ContentDisposition]!!.contains("shared%20file.txt"))

        val forbidden = client.get("/api/files/owned-b") {
            localHeaders()
            bearerAuth(owner.token)
        }
        assertEquals(HttpStatusCode.Forbidden, forbidden.status)
    }

    @Test
    fun downloadTicketsAreSessionBoundOneUseAndStreamTheFile() = testApplication {
        val manager = newManager()
        val storage = FakeTransferStorage()
        val registry = SharedFileRegistry()
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST),
                sharedFiles = registry,
                transferStorage = storage,
            )
        }
        val owner = pairAndApprove(client, manager, "Ticket owner")
        val other = pairAndApprove(client, manager, "Other session")
        val bytes = "ticketed large-file stream".toByteArray()
        storage.addPublished("ticketed-file", "archive.bin", bytes, sha256(bytes))
        registry.register(
            SharedFileEntry("ticketed-file", owner.sessionId, "archive.bin", bytes.size.toLong(), sha256(bytes)),
        )
        registry.register(
            SharedFileEntry("other-file", other.sessionId, "private.bin", 4L, sha256(byteArrayOf(1, 2, 3, 4))),
        )

        val crossSessionTicket = client.post("/api/files/other-file/download-ticket") {
            localHeaders()
            bearerAuth(owner.token)
        }
        assertEquals(HttpStatusCode.Forbidden, crossSessionTicket.status)

        val ticketResponse = client.post("/api/files/ticketed-file/download-ticket") {
            localHeaders()
            bearerAuth(owner.token)
        }
        assertEquals(HttpStatusCode.OK, ticketResponse.status)
        val ticket = json(ticketResponse.bodyAsText())["ticket"]!!.jsonPrimitive.content

        val streamedDownload = client.get("/api/files/ticketed-file?ticket=$ticket") { localHeaders() }
        assertEquals(HttpStatusCode.OK, streamedDownload.status)
        assertArrayEquals(bytes, streamedDownload.body<ByteArray>())
        assertTrue(streamedDownload.headers[HttpHeaders.ContentDisposition]!!.startsWith("attachment;"))

        val reusedTicket = client.get("/api/files/ticketed-file?ticket=$ticket") { localHeaders() }
        assertEquals(HttpStatusCode.Unauthorized, reusedTicket.status)
    }

    @Test
    fun incompleteUploadAndWrongDigestFailAndDeletePartialRows() = testApplication {
        val manager = newManager()
        val storage = FakeTransferStorage()
        val pending = FakePendingTransferStore()
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST),
                incomingFileWriter = IncomingFileWriter(storage, pending),
                transferStorage = storage,
            )
        }
        val credentials = pairAndApprove(client, manager)
        val payload = byteArrayOf(1, 2, 3)

        val earlyEof = client.post("/api/files/upload") {
            localHeaders()
            bearerAuth(credentials.token)
            header("X-File-Name", "short.bin")
            setBody(object : OutgoingContent.ReadChannelContent() {
                override val contentType = ContentType.Application.OctetStream
                override val contentLength = 8L
                override fun readFrom() = ByteReadChannel(payload)
            })
        }
        assertEquals(HttpStatusCode(422, "Unprocessable Entity"), earlyEof.status)
        assertTrue(storage.files.isEmpty())
        assertTrue(pending.records().isEmpty())
        assertEquals(1, storage.deletedPendingIds.size)

        val wrongHash = client.post("/api/files/upload") {
            localHeaders()
            bearerAuth(credentials.token)
            header("X-File-Name", "wrong-hash.bin")
            header("X-File-Sha256", "0".repeat(64))
            contentType(ContentType.Application.OctetStream)
            setBody(payload)
        }
        assertEquals(HttpStatusCode(422, "Unprocessable Entity"), wrongHash.status)
        assertTrue(storage.files.isEmpty())
        assertTrue(pending.records().isEmpty())
        assertEquals(2, storage.deletedPendingIds.size)
    }

    @Test
    fun diskFullReturns507AndCancellationRollsBackThePendingRecord() = testApplication {
        val manager = newManager()
        val storage = FakeTransferStorage().apply { failWrites = true }
        val pending = FakePendingTransferStore()
        application {
            configureDropTabServer(
                sessionManager = manager,
                allowedHostPorts = setOf(ALLOWED_HOST),
                incomingFileWriter = IncomingFileWriter(storage, pending),
                transferStorage = storage,
            )
        }
        val credentials = pairAndApprove(client, manager)
        val response = client.post("/api/files/upload") {
            localHeaders()
            bearerAuth(credentials.token)
            header("X-File-Name", "disk-full.bin")
            contentType(ContentType.Application.OctetStream)
            setBody(byteArrayOf(1, 2, 3))
        }
        assertEquals(HttpStatusCode(507, "Insufficient Storage"), response.status)
        assertTrue(storage.files.isEmpty())
        assertTrue(pending.records().isEmpty())
        assertEquals(1, storage.deletedPendingIds.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun cancellingAnActiveTransferMarksItCancelledAndCleansThePendingFile() = runTest {
        val storage = FakeTransferStorage()
        val pending = FakePendingTransferStore()
        val writer = IncomingFileWriter(storage, pending)
        val tracker = TransferProgressTracker()
        val transferId = "cancel-me"
        val source = ByteChannel(autoFlush = true)
        val transferJob = launch {
            writer.write(source, "cancel.bin", expectedLength = 10L)
        }
        tracker.begin(
            transferId = transferId,
            direction = TransferDirection.UPLOAD,
            fileName = "cancel.bin",
            totalBytes = 10L,
            job = transferJob,
        )
        runCurrent()
        assertEquals(1, pending.records().size)

        assertTrue(tracker.cancelTransfer(transferId))
        runCurrent()
        transferJob.join()

        assertEquals(TransferStatus.CANCELLED, tracker.progress.value.single().status)
        assertTrue(storage.files.isEmpty())
        assertTrue(pending.records().isEmpty())
        assertEquals(1, storage.deletedPendingIds.size)
        assertFalse(tracker.cancelTransfer(transferId))
    }

    @Test
    fun progressCountersRemainLongBeyondTwoGiB() {
        val tracker = TransferProgressTracker()
        val total = 3L * 1024L * 1024L * 1024L
        val transferred = 2L * 1024L * 1024L * 1024L + 17L
        tracker.begin(
            transferId = "large",
            direction = TransferDirection.DOWNLOAD,
            fileName = "large.bin",
            totalBytes = total,
            job = Job(),
        )
        tracker.update("large", transferred)

        val progress = tracker.progress.value.single()
        assertEquals(transferred, progress.bytesTransferred)
        assertEquals(total, progress.totalBytes)
        assertTrue(progress.bytesTransferred > Int.MAX_VALUE.toLong())
        assertEquals(66L, progress.percentComplete)
    }

    @Test
    fun reconcilerDeletesOrphanPendingRowsButPreservesPublishedRows() = runTest {
        val storage = FakeTransferStorage()
        val pendingStore = FakePendingTransferStore()
        val orphan = storage.createPendingFile("orphan.bin")
        val published = storage.createPendingFile("published.bin")
        pendingStore.save(PendingTransferRecord(published.uri, 10L))
        storage.publishPendingFile(published.fileId)

        PendingTransferReconciler(storage, pendingStore).reconcile()

        assertFalse(storage.files.containsKey(orphan.fileId))
        assertTrue(storage.deletedPendingIds.contains(orphan.fileId))
        assertTrue(storage.files.containsKey(published.fileId))
        assertFalse(storage.files.getValue(published.fileId).pending)
        assertTrue(pendingStore.records().isEmpty())
    }

    private fun newManager() = SessionManager().also(managers::add)

    private suspend fun pairAndApprove(
        client: HttpClient,
        manager: SessionManager,
        label: String = "Transfer test",
    ): Credentials {
        val pin = manager.generatePin()
        val pairing = client.post("/api/pair/request") {
            localHeaders()
            contentType(ContentType.Application.Json)
            setBody("""{"pin":"$pin","clientLabel":"$label"}""")
        }
        assertEquals(HttpStatusCode.Accepted, pairing.status)
        val requestId = json(pairing.bodyAsText())["requestId"]!!.jsonPrimitive.content
        assertTrue(manager.approve(requestId))
        val status = client.get("/api/pair/status/$requestId") { localHeaders() }
        val body = json(status.bodyAsText())
        return Credentials(
            sessionId = body["sessionId"]!!.jsonPrimitive.content,
            token = body["token"]!!.jsonPrimitive.content,
        )
    }

    private fun HttpRequestBuilder.localHeaders() {
        header(HttpHeaders.Host, ALLOWED_HOST)
        header("Origin", ALLOWED_ORIGIN)
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun urlEncode(text: String): String = URLEncoder.encode(text, StandardCharsets.UTF_8)

    private data class Credentials(val sessionId: String, val token: String)

    private class FakePendingTransferStore : PendingTransferStore {
        private val stored = linkedMapOf<String, PendingTransferRecord>()

        override suspend fun save(record: PendingTransferRecord) {
            stored[record.uri] = record
        }

        override suspend fun remove(uri: String) {
            stored.remove(uri)
        }

        override suspend fun records(): List<PendingTransferRecord> = stored.values.toList()
    }

    private class FakeTransferStorage : TransferStorage, PendingMediaStore {
        data class FileRecord(
            val id: String,
            val name: String,
            var bytes: ByteArray = byteArrayOf(),
            var pending: Boolean = true,
            var sha256: String? = null,
        )

        val files = linkedMapOf<String, FileRecord>()
        val deletedPendingIds = mutableListOf<String>()
        var failWrites: Boolean = false
        private var nextId = 1

        override suspend fun createPendingFile(displayName: String): PendingTransferFile {
            val name = FilenameSanitizer().uniqueName(displayName) { candidate ->
                files.values.any { it.name == candidate }
            }
            val id = "fake://file-${nextId++}"
            files[id] = FileRecord(id, name)
            return PendingTransferFile(id, id, name)
        }

        override suspend fun openOutputStream(fileId: String): OutputStream {
            val record = requireNotNull(files[fileId])
            val buffer = ByteArrayOutputStream()
            return object : OutputStream() {
                override fun write(value: Int) {
                    if (failWrites) throw IOException("No space left on device")
                    buffer.write(value)
                }

                override fun write(source: ByteArray, offset: Int, length: Int) {
                    if (failWrites) throw IOException("No space left on device")
                    buffer.write(source, offset, length)
                }

                override fun close() {
                    record.bytes = buffer.toByteArray()
                    buffer.close()
                }
            }
        }

        override suspend fun publishPendingFile(fileId: String) {
            requireNotNull(files[fileId]).pending = false
        }

        override suspend fun deletePendingFile(fileId: String) {
            val record = files[fileId]
            if (record?.pending == true) {
                files.remove(fileId)
                deletedPendingIds += fileId
            }
        }

        override suspend fun describeFile(fileId: String): StoredTransferFile? = files[fileId]
            ?.takeUnless { it.pending }
            ?.let { record ->
                StoredTransferFile(
                    fileId = fileId,
                    displayName = record.name,
                    sizeBytes = record.bytes.size.toLong(),
                    sha256 = record.sha256,
                )
            }

        override suspend fun openInputStream(fileId: String): InputStream? = files[fileId]
            ?.takeUnless { it.pending }
            ?.let { ByteArrayInputStream(it.bytes) }

        override suspend fun pendingFileIds(): Set<String> = files.values
            .filter { it.pending }
            .mapTo(linkedSetOf()) { it.id }

        override suspend fun isPending(uri: String): Boolean? = files[uri]?.pending

        override suspend fun deleteIfPending(uri: String): Boolean {
            val wasPending = files[uri]?.pending == true
            deletePendingFile(uri)
            return wasPending && uri !in files
        }

        fun addPublished(id: String, name: String, bytes: ByteArray, sha256: String) {
            files[id] = FileRecord(id, name, bytes, pending = false, sha256 = sha256)
        }

        fun singleFile(): FileRecord = files.values.single()
    }

    companion object {
        private const val ALLOWED_HOST = "127.0.0.1:8080"
        private const val ALLOWED_ORIGIN = "http://127.0.0.1:8080"
    }
}
