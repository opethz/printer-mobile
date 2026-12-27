package com.rawthermal.app.share

import java.io.File

/**
 * What another app handed us, before any interpretation.
 *
 * Field names match what the TypeScript parser expects. Deciding whether this is text or a
 * file, validating the base64, and choosing a display name all happen in
 * `src/services/share/sharedPayload.ts`, where it can be unit tested.
 *
 * When a shared URI is copied straight to app cacheDir, [cacheFilePath] holds that local copy
 * so ephemeral `content://` grants (e.g. from Shopee or File Managers) can safely expire.
 */
data class SharedIntentPayload(
    val text: String? = null,
    val name: String? = null,
    val mimeType: String? = null,
    val base64: String? = null,
    val cacheFilePath: String? = null
)

/**
 * Holds a payload until the web layer collects it.
 *
 * A share intent arrives before the webview exists (cold start) or independently of it (warm
 * start), so the payload cannot be delivered by a direct call. MainActivity stores it here and
 * pings the webview; the plugin then hands it over exactly once.
 */
object SharedIntentHolder {

    @Volatile
    private var payload: SharedIntentPayload? = null

    @Synchronized
    fun set(value: SharedIntentPayload) {
        val previous = payload
        payload = value
        if (previous?.cacheFilePath != null && previous.cacheFilePath != value.cacheFilePath) {
            discardFile(previous.cacheFilePath)
        }
    }

    /** Read without consuming, for "is there anything waiting?" checks. */
    @Synchronized
    fun peek(): SharedIntentPayload? = payload

    /**
     * Returns the payload and clears it, so a single share is never printed twice — including
     * across a configuration change that re-runs the activity.
     */
    @Synchronized
    fun consume(): SharedIntentPayload? {
        val value = payload
        payload = null
        return value
    }

    fun discardFile(path: String?) {
        if (path.isNullOrBlank()) return
        try {
            val file = File(path)
            if (file.exists()) {
                file.delete()
            }
        } catch (_: Exception) {
            // Best-effort cleanup only.
        }
    }
}
