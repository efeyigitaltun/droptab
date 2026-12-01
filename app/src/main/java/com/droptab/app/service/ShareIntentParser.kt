package com.droptab.app.service

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.ClipDescription
import android.net.Uri
import android.os.Parcelable
import androidx.core.content.IntentCompat
import java.io.FileNotFoundException
import java.io.InputStream
import kotlinx.coroutines.CancellationException

/** User-selected content forwarded from Android's Share Sheet without copying it to cache. */
data class SharedContent(
    val uris: List<String>,
    val text: String?,
)

sealed interface ShareIntentParseResult {
    data class Shared(val content: SharedContent) : ShareIntentParseResult
    data object Unsupported : ShareIntentParseResult
    data object Empty : ShareIntentParseResult
}

sealed interface ShareUriReadResult<out T> {
    data class Readable<T>(val value: T) : ShareUriReadResult<T>
    data class RequiresReselection(val uri: String) : ShareUriReadResult<Nothing> {
        val message: String = "Dosyaya erişim izni sona erdi. Lütfen dosyayı yeniden seçin."
    }
    data class Failed(val uri: String, val cause: Exception) : ShareUriReadResult<Nothing>
}

/** Parses only supported share actions and retains content:// URIs as references. */
object ShareIntentParser {
    const val EXTRA_SOURCE_ACTION = "com.droptab.app.extra.SOURCE_SHARE_ACTION"

    fun parse(
        action: String?,
        singleUri: String? = null,
        multipleUris: List<String> = emptyList(),
        clipDataUris: List<String> = emptyList(),
        sharedText: String? = null,
    ): ShareIntentParseResult {
        if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) {
            return ShareIntentParseResult.Unsupported
        }

        val uris = (listOfNotNull(singleUri) + multipleUris + clipDataUris)
            .filter(::isReadableContentUri)
            .distinct()
        val text = sharedText?.takeIf { it.isNotBlank() }
        if (uris.isEmpty() && text == null) return ShareIntentParseResult.Empty
        return ShareIntentParseResult.Shared(SharedContent(uris, text))
    }

    fun parse(intent: Intent): ShareIntentParseResult {
        val sourceAction = runCatching { intent.getStringExtra(EXTRA_SOURCE_ACTION) }.getOrNull()
        val action = sourceAction ?: intent.action
        val singleUri = if (action == Intent.ACTION_SEND) {
            runCatching {
                IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Parcelable::class.java) as? Uri
            }.getOrNull()?.toString()
        } else {
            null
        }
        val multipleUris = if (action == Intent.ACTION_SEND_MULTIPLE) {
            runCatching {
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Parcelable::class.java)
                    .orEmpty()
                    .mapNotNull { it as? Uri }
                    .map(Uri::toString)
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }
        val clipUris = runCatching {
            buildList {
                intent.clipData?.let { clipData ->
                    for (index in 0 until clipData.itemCount) {
                        clipData.getItemAt(index).uri?.let { add(it.toString()) }
                    }
                }
                intent.data?.let { add(it.toString()) }
            }
        }.getOrDefault(emptyList())
        val text = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() }.getOrNull()
        return parse(action, singleUri, multipleUris, clipUris, text)
    }

    /** Wraps the entire URI read/stream operation so permission expiry becomes actionable. */
    fun <T> readUri(uri: String, operation: () -> T): ShareUriReadResult<T> = try {
        ShareUriReadResult.Readable(operation())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: SecurityException) {
        ShareUriReadResult.RequiresReselection(uri)
    } catch (failure: Exception) {
        ShareUriReadResult.Failed(uri, failure)
    }

    private fun isReadableContentUri(value: String): Boolean =
        value.startsWith("content://", ignoreCase = true) && value.none(Char::isISOControl)
}

/** Explicit service handoff that carries ClipData and transient URI read grants forward. */
object ShareIntentForwarder {
    fun createServiceIntent(context: Context, source: Intent): Intent? {
        val parsed = ShareIntentParser.parse(source)
        val content = (parsed as? ShareIntentParseResult.Shared)?.content ?: return null
        val originalAction = source.action ?: return null
        val originalClipData = runCatching { source.clipData }.getOrNull()
        return runCatching {
            Intent(source).apply {
                component = android.content.ComponentName(context, DropTabService::class.java)
                putExtra(ShareIntentParser.EXTRA_SOURCE_ACTION, originalAction)
                action = DropTabService.ACTION_START
                if (content.uris.isNotEmpty()) {
                    clipData = mergeUriClipData(context, originalClipData, content.uris)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
        }.getOrNull()
    }

    private fun mergeUriClipData(context: Context, original: ClipData?, uris: List<String>): ClipData {
        val resultUris = buildSet {
            if (original != null) {
                for (index in 0 until original.itemCount) {
                    original.getItemAt(index).uri?.toString()?.let(::add)
                }
            }
        }
        var result = original?.let(::ClipData)
        uris.filterNot(resultUris::contains).forEach { value ->
            val uri = Uri.parse(value)
            if (result == null) {
                result = ClipData(
                    ClipDescription("DropTab shared content", arrayOf(ClipDescription.MIMETYPE_TEXT_URILIST)),
                    ClipData.Item(uri),
                )
            } else {
                result.addItem(ClipData.Item(uri))
            }
        }
        return requireNotNull(result)
    }
}

/** Opens a shared URI lazily; callers should stream from the provided InputStream. */
object SharedUriReader {
    fun <T> withInputStream(
        context: Context,
        uri: Uri,
        consume: (InputStream) -> T,
    ): ShareUriReadResult<T> {
        val result = ShareIntentParser.readUri(uri.toString()) {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw FileNotFoundException("Shared content is unavailable")
            input.use(consume)
        }
        if (result is ShareUriReadResult.RequiresReselection) {
            DropTabService.reportShareReadFailure(result)
        }
        return result
    }
}
