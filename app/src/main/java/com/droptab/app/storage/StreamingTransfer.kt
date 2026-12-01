package com.droptab.app.storage

import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext


const val TRANSFER_BUFFER_SIZE: Int = 64 * 1024

sealed class TransferValidationException(message: String, cause: Throwable? = null) : IOException(message, cause)

class TransferStreamException(
    val bytesReceived: Long,
    cause: IOException,
) : TransferValidationException("Upload stream failed after $bytesReceived bytes", cause)

class TransferLengthMismatchException(
    val expectedBytes: Long,
    val actualBytes: Long,
) : TransferValidationException("Expected $expectedBytes bytes but received $actualBytes")

class TransferHashMismatchException : TransferValidationException("SHA-256 digest does not match")

class InvalidTransferException(message: String) : IllegalArgumentException(message)

data class StreamCopyResult(val bytesTransferred: Long, val sha256: String)

/** Copies request bytes in bounded chunks and verifies both declared length and optional digest. */
object StreamingTransfer {
    suspend fun receive(
        source: ByteReadChannel,
        destination: OutputStream,
        expectedLength: Long,
        expectedSha256: String? = null,
        onProgress: (Long) -> Unit = {},
    ): StreamCopyResult {
        require(expectedLength > 0) { "Content-Length must be greater than zero" }
        val normalizedExpectedHash = expectedSha256?.lowercase()
        if (normalizedExpectedHash != null && !SHA256_PATTERN.matches(normalizedExpectedHash)) {
            throw InvalidTransferException("X-File-Sha256 must contain 64 hexadecimal characters")
        }

        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
        var transferred = 0L
        var primaryFailure: Throwable? = null
        try {
            while (true) {
                val count = try {
                    source.readAvailable(buffer, 0, buffer.size)
                } catch (failure: IOException) {
                    throw TransferStreamException(transferred, failure)
                }
                if (count < 0) break
                if (count == 0) {
                    delay(1)
                    continue
                }
                val nextCount = Math.addExact(transferred, count.toLong())
                if (nextCount > expectedLength) {
                    throw TransferLengthMismatchException(expectedLength, nextCount)
                }
                digest.update(buffer, 0, count)
                withContext(Dispatchers.IO) {
                    destination.write(buffer, 0, count)
                }
                transferred = nextCount
                onProgress(transferred)
            }

            if (transferred != expectedLength) {
                throw TransferLengthMismatchException(expectedLength, transferred)
            }
            val actualHash = digest.digest().toHex()
            if (normalizedExpectedHash != null && actualHash != normalizedExpectedHash) {
                throw TransferHashMismatchException()
            }
            withContext(Dispatchers.IO) { destination.flush() }
            return StreamCopyResult(transferred, actualHash)
        } catch (failure: Throwable) {
            primaryFailure = failure
            throw failure
        } finally {
            try {
                withContext(Dispatchers.IO) { destination.close() }
            } catch (closeFailure: Throwable) {
                val original = primaryFailure
                if (original != null) original.addSuppressed(closeFailure) else throw closeFailure
            }
        }
    }

    /** Bounded blocking copy for download response bodies. */
    fun send(
        source: InputStream,
        destination: OutputStream,
        onProgress: (Long) -> Unit = {},
    ): Long {
        val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
        var transferred = 0L
        while (true) {
            val count = source.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            destination.write(buffer, 0, count)
            transferred = Math.addExact(transferred, count.toLong())
            onProgress(transferred)
        }
        destination.flush()
        return transferred
    }

    private fun ByteArray.toHex(): String = joinToString(separator = "") { byte ->
        "%02x".format(byte.toInt() and 0xff)
    }

    val SHA256_PATTERN = Regex("[0-9a-fA-F]{64}")
}
