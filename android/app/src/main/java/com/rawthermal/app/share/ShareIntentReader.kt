package com.rawthermal.app.share

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import android.util.Log
import androidx.core.content.IntentCompat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Turns an incoming share/view intent into a [SharedIntentPayload].
 *
 * Copies any shared `content://` stream straight into the app's cacheDir (falling back to
 * in-memory bytes if caching fails) while the temporary URI permission is still valid.
 */
object ShareIntentReader {

    private const val TAG = "ShareIntentReader"
    private const val CACHE_SUBDIR = "incoming_share"

    /**
     * Upper bound for a shared file. Everything is eventually base64 encoded (~1.33x) when
     * handed to the WebView, so an unbounded read of a large PDF would be an OOM crash rather
     * than a failed print.
     */
    private const val MAX_FILE_BYTES = 25 * 1024 * 1024

    fun read(context: Context, intent: Intent?): SharedIntentPayload? {
        if (intent == null) return null

        return when (intent.action) {
            Intent.ACTION_SEND -> readSend(context, intent)
            Intent.ACTION_VIEW -> readUri(context, intent.data, intent.type)
            else -> null
        }
    }

    private fun readSend(context: Context, intent: Intent): SharedIntentPayload? {
        // A share carrying both text and a stream is a file share whose text is only a
        // description, so the stream wins. Some apps (Shopee, file managers) attach the URI
        // via clipData instead of EXTRA_STREAM, so fall back to clipData when EXTRA_STREAM is absent.
        val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri
        if (stream != null) {
            val fromStream = readUri(context, stream, intent.type)
            if (fromStream != null) return fromStream
        }

        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        if (text.isNullOrEmpty()) return null

        return SharedIntentPayload(
            text = text,
            name = intent.getStringExtra(Intent.EXTRA_SUBJECT),
            mimeType = intent.type ?: "text/plain"
        )
    }

    private fun readUri(context: Context, uri: Uri?, mimeType: String?): SharedIntentPayload? {
        if (uri == null) return null

        // Prefer a concrete MIME type over wildcards such as "image/*" or "*/*".
        val resolvedMime = mimeType
            ?.takeIf { it.isNotBlank() && !it.endsWith("/*") && it != "*/*" }
            ?: runCatching { context.contentResolver.getType(uri) }.getOrNull()
                ?.takeIf { it.isNotBlank() }
            ?: mimeType?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"

        val name = displayName(context, uri)

        val cachedPath = copyToCache(context, uri)
        if (cachedPath != null) {
            return SharedIntentPayload(
                name = name,
                mimeType = resolvedMime,
                cacheFilePath = cachedPath
            )
        }

        // Fallback when writing to cacheDir fails: read straight into memory now.
        val bytes = readBytes(context, uri) ?: return null
        return SharedIntentPayload(
            name = name,
            mimeType = resolvedMime,
            // NO_WRAP keeps the string free of newlines; the TS parser tolerates them anyway.
            base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        )
    }

    private fun copyToCache(context: Context, uri: Uri): String? {
        var target: File? = null
        return try {
            val dir = File(context.cacheDir, CACHE_SUBDIR)
            if (!dir.exists() && !dir.mkdirs()) {
                return null
            }

            target = File(dir, "share_${System.nanoTime()}.bin")
            val input = context.contentResolver.openInputStream(uri) ?: return null
            input.use { stream ->
                FileOutputStream(target).use { output ->
                    val chunk = ByteArray(16 * 1024)
                    var total = 0

                    while (true) {
                        val read = stream.read(chunk)
                        if (read <= 0) break

                        total += read
                        if (total > MAX_FILE_BYTES) {
                            Log.w(TAG, "Shared file exceeds $MAX_FILE_BYTES bytes, ignoring")
                            target.delete()
                            return null
                        }
                        output.write(chunk, 0, read)
                    }
                }
            }

            if (target.length() <= 0L) {
                target.delete()
                return null
            }

            target.absolutePath
        } catch (e: Exception) {
            target?.delete()
            Log.e(TAG, "Failed to cache shared file: ${e.message}", e)
            null
        }
    }

    private fun readBytes(context: Context, uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var total = 0

                while (true) {
                    val read = input.read(chunk)
                    if (read <= 0) break

                    total += read
                    if (total > MAX_FILE_BYTES) {
                        Log.w(TAG, "Shared file exceeds $MAX_FILE_BYTES bytes, ignoring")
                        return null
                    }
                    buffer.write(chunk, 0, read)
                }

                buffer.toByteArray()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read shared file: ${e.message}", e)
            null
        }
    }

    /**
     * The sender's file name, when the content provider exposes one. Without it the TS side
     * derives a name from the MIME type.
     */
    private fun displayName(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver
                .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
                }
        } catch (e: Exception) {
            Log.w(TAG, "Could not read display name: ${e.message}")
            null
        }
    }
}
