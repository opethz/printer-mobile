package com.rawthermal.app.plugin

import android.util.Base64
import android.util.Log
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.rawthermal.app.share.SharedIntentHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Hands the web layer whatever another app shared with us.
 *
 * Why this is a plugin and not `App.getLaunchUrl()`: that API — and the `appUrlOpen` event —
 * only fire for URL schemes / deep links. An Android share sends `EXTRA_TEXT` or
 * `EXTRA_STREAM`, which never reaches them. See
 * docs/plans/2026-09-29-rawbt-parity-analysis.md section 6.
 *
 * The web layer *pulls* rather than being pushed to. On a cold start the share intent arrives
 * before the webview has run any JavaScript, so a pushed event would be dispatched into a page
 * that has no listener yet; MainActivity still pings the webview, but the pull is what makes
 * cold start reliable.
 */
@CapacitorPlugin(name = "ShareIntent")
class ShareIntentPlugin : Plugin() {

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    @PluginMethod
    fun hasSharedPayload(call: PluginCall) {
        call.resolve(JSObject().put("available", SharedIntentHolder.peek() != null))
    }

    /**
     * Consumes the payload, so one share can never be printed twice — including when the
     * activity is recreated on a configuration change.
     */
    @PluginMethod
    fun getSharedPayload(call: PluginCall) {
        val payload = SharedIntentHolder.consume()

        if (payload == null) {
            // An empty object means "nothing waiting"; the TS bridge turns that into null.
            call.resolve(JSObject())
            return
        }

        val cachePath = payload.cacheFilePath
        if (cachePath != null) {
            scope.launch {
                val base64 = withContext(Dispatchers.IO) {
                    try {
                        val file = File(cachePath)
                        if (file.exists()) {
                            Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                        } else {
                            Log.w("ShareIntentPlugin", "Cached share file missing: $cachePath")
                            null
                        }
                    } catch (e: Exception) {
                        Log.e("ShareIntentPlugin", "Failed to read cached share file: ${e.message}", e)
                        null
                    } finally {
                        SharedIntentHolder.discardFile(cachePath)
                    }
                }

                val result = JSObject()
                if (base64 != null) {
                    payload.name?.let { result.put("name", it) }
                    payload.mimeType?.let { result.put("mimeType", it) }
                    result.put("base64", base64)
                }
                call.resolve(result)
            }
            return
        }

        val result = JSObject()
        // Only set the keys that actually carry a value. JSONObject.put(key, null) would drop
        // the key anyway, and being explicit keeps the TS side's null checks honest.
        payload.text?.let { result.put("text", it) }
        payload.name?.let { result.put("name", it) }
        payload.mimeType?.let { result.put("mimeType", it) }
        payload.base64?.let { result.put("base64", it) }

        call.resolve(result)
    }

    override fun handleOnDestroy() {
        scope.cancel()
        super.handleOnDestroy()
    }
}
