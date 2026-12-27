package com.rawthermal.app.printservice

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.util.Log
import android.widget.Toast
import com.rawthermal.app.bluetooth.BluetoothPrinterManager
import com.rawthermal.app.config.AppSettings
import com.rawthermal.app.config.PrinterConfig
import com.rawthermal.app.config.PrinterConfigManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream

/**
 * Translucent Activity that handles 1-tap direct printing via `rawthermal://print` deep links.
 *
 * Parses the payload on Dispatchers.IO, encodes ESC/POS using the existing EscPosEncoder,
 * sends through BluetoothPrinterManager.withPrintConnection (reusing the shared RFCOMM socket),
 * and finishes immediately so focus returns to the caller (e.g., Chrome Android POS).
 */
class QuickPrintActivity : Activity() {

    companion object {
        private const val TAG = "QuickPrintActivity"

        private const val DEEP_LINK_SCHEME = "rawthermal"
        private const val DEEP_LINK_HOST = "print"

        private const val FORMAT_RASTER_GZ = "raster_gz"
        private const val FORMAT_PNG = "png"

        private const val PAPER_WIDTH_58MM_PX = 384
        private const val PAPER_WIDTH_80MM_PX = 576
        private const val MAX_DECOMPRESSED_BYTES = 2 * 1024 * 1024 // 2 MB zip-bomb guard

        private const val DEFAULT_FEED_LINES = 3
        private const val MIN_FEED_LINES = 0
        private const val MAX_FEED_LINES = 10

        private const val PNG_THRESHOLD = 175f

        private const val MAX_BITMAP_WIDTH_PX = 2048

        // Process-wide single-flight guard so rapid double-taps never stack BT connections
        private val isPrinting = AtomicBoolean(false)

        // Application-scoped coroutine scope so a system pause on the translucent Activity
        // cannot interrupt an in-flight RFCOMM chunk write mid-receipt.
        private val printScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        disableTransitions()
        super.onCreate(savedInstanceState)
        handlePrintIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePrintIntent(intent)
    }

    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun disableTransitions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun handlePrintIntent(intent: Intent?) {
        val uri = intent?.data
        if (intent?.action != Intent.ACTION_VIEW ||
            uri == null ||
            !uri.scheme.equals(DEEP_LINK_SCHEME, ignoreCase = true) ||
            !uri.host.equals(DEEP_LINK_HOST, ignoreCase = true)
        ) {
            Log.w(TAG, "Ignoring invalid deep link intent: action=${intent?.action}, uri=$uri")
            finish()
            return
        }

        if (!isPrinting.compareAndSet(false, true)) {
            Log.d(TAG, "Print already in flight; ignoring duplicate deep link tap")
            Toast.makeText(applicationContext, "Cetak sedang berjalan...", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        val appContext = applicationContext
        val configManager = PrinterConfigManager(appContext)
        val currentPrinter = configManager.getCurrentPrinter()

        if (currentPrinter == null || !currentPrinter.transport.equals("classic", ignoreCase = true)) {
            val reason = if (currentPrinter == null) {
                "No active printer configured"
            } else {
                "Active printer '${currentPrinter.name}' uses transport '${currentPrinter.transport}'"
            }
            Log.w(TAG, "Cannot direct-print: $reason")
            Toast.makeText(
                appContext,
                "Hubungkan printer Classic di Raw Thermal dulu",
                Toast.LENGTH_LONG
            ).show()
            isPrinting.set(false)
            finish()
            return
        }

        val settings = configManager.getAppSettings()
        val activityRef = WeakReference<Activity>(this)

        Toast.makeText(
            appContext,
            "Mencetak ke ${currentPrinter.name}...",
            Toast.LENGTH_SHORT
        ).show()

        printScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    executePrint(appContext, uri, currentPrinter, settings)
                }

                if (result.isFailure) {
                    val errorMsg = result.exceptionOrNull()?.message?.takeIf { it.isNotBlank() }
                        ?: "Terjadi kesalahan saat mencetak"
                    Log.e(TAG, "Quick print failed: $errorMsg", result.exceptionOrNull())
                    Toast.makeText(appContext, "Gagal cetak: $errorMsg", Toast.LENGTH_LONG).show()
                } else {
                    Log.d(TAG, "Quick print completed to ${currentPrinter.name}")
                }
            } catch (e: Exception) {
                val errorMsg = e.message?.takeIf { it.isNotBlank() }
                    ?: "Terjadi kesalahan saat mencetak"
                Log.e(TAG, "Unexpected quick print error: $errorMsg", e)
                Toast.makeText(appContext, "Gagal cetak: $errorMsg", Toast.LENGTH_LONG).show()
            } finally {
                isPrinting.set(false)
                activityRef.get()?.let { act ->
                    if (!act.isFinishing && !act.isDestroyed) {
                        act.finish()
                    }
                }
            }
        }
    }

    private suspend fun executePrint(
        appContext: android.content.Context,
        uri: Uri,
        printer: PrinterConfig,
        settings: AppSettings
    ): Result<Unit> {
        val job = try {
            parsePrintRequest(uri, printer, settings)
        } catch (e: Exception) {
            return Result.failure(e)
        }

        val bluetoothManager = BluetoothPrinterManager(appContext)
        if (!bluetoothManager.isBluetoothEnabled()) {
            return Result.failure(Exception("Bluetooth tidak aktif. Nyalakan Bluetooth dulu."))
        }

        val encoder = EscPosEncoder()
            .initialize()
            .image(job.rasterData, job.width, job.height)

        if (job.feedLines > 0) {
            encoder.feed(job.feedLines)
        }
        if (job.autoCut) {
            encoder.cut()
        }

        val escPosBytes = encoder.encode()
        Log.d(
            TAG,
            "Sending quick print job (${job.width}x${job.height}px, feed=${job.feedLines}, cut=${job.autoCut}, ${escPosBytes.size} bytes) to ${printer.name} (${printer.address})"
        )

        return bluetoothManager.withPrintConnection(printer.address) { write ->
            write(escPosBytes).getOrThrow()
        }
    }

    private data class ParsedPrintJob(
        val rasterData: ByteArray,
        val width: Int,
        val height: Int,
        val feedLines: Int,
        val autoCut: Boolean
    )

    private fun parsePrintRequest(
        uri: Uri,
        printer: PrinterConfig,
        settings: AppSettings
    ): ParsedPrintJob {
        val fmt = uri.getQueryParameter("fmt")?.trim()?.lowercase()
            ?: throw IllegalArgumentException("Parameter 'fmt' wajib diisi (raster_gz atau png)")

        val paperParam = uri.getQueryParameter("paper")?.trim()
        val paperWidthMm = when (paperParam) {
            "80" -> 80
            "58" -> 58
            else -> if (printer.paperWidth == 80) 80 else 58
        }
        val defaultWidthPx = if (paperWidthMm == 80) PAPER_WIDTH_80MM_PX else PAPER_WIDTH_58MM_PX

        val widthParamRaw = uri.getQueryParameter("w")?.trim()
        val widthParam = if (!widthParamRaw.isNullOrEmpty()) {
            widthParamRaw.toIntOrNull()
                ?: throw IllegalArgumentException("Parameter 'w' tidak valid: $widthParamRaw")
        } else {
            null
        }

        val heightParamRaw = uri.getQueryParameter("h")?.trim()
        val heightParam = if (!heightParamRaw.isNullOrEmpty()) {
            heightParamRaw.toIntOrNull()
                ?: throw IllegalArgumentException("Parameter 'h' tidak valid: $heightParamRaw")
        } else {
            null
        }

        val feedLines = uri.getQueryParameter("feed")?.trim()?.toIntOrNull()
            ?.coerceIn(MIN_FEED_LINES, MAX_FEED_LINES)
            ?: DEFAULT_FEED_LINES

        val autoCut = when (uri.getQueryParameter("cut")?.trim()) {
            "1" -> true
            "0" -> false
            else -> settings.autoCut
        }

        val dataParam = uri.getQueryParameter("d")
        if (dataParam.isNullOrBlank()) {
            throw IllegalArgumentException("Parameter 'd' (Base64URL payload) wajib diisi")
        }

        val decodedPayload = try {
            Base64.decode(dataParam, Base64.URL_SAFE or Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Payload 'd' bukan Base64URL yang valid")
        }

        return when (fmt) {
            FORMAT_RASTER_GZ -> {
                val width = widthParam ?: defaultWidthPx
                if (width <= 0 || width > MAX_BITMAP_WIDTH_PX || width % 8 != 0) {
                    throw IllegalArgumentException("Parameter 'w' untuk raster_gz wajib kelipatan 8 (1..$MAX_BITMAP_WIDTH_PX), dapat: $width")
                }

                val height = heightParam
                    ?: throw IllegalArgumentException("Parameter 'h' wajib diisi untuk raster_gz")
                if (height <= 0) {
                    throw IllegalArgumentException("Parameter 'h' wajib lebih dari 0, dapat: $height")
                }

                val widthBytes = width / 8
                val expectedBytesLong = widthBytes.toLong() * height.toLong()
                if (expectedBytesLong <= 0L || expectedBytesLong > MAX_DECOMPRESSED_BYTES) {
                    throw IllegalArgumentException("Ukuran raster melebihi batas aman 2 MB")
                }
                val expectedBytes = expectedBytesLong.toInt()

                val rasterData = gunzipWithLimit(decodedPayload, MAX_DECOMPRESSED_BYTES)
                if (rasterData.size != expectedBytes) {
                    throw IllegalArgumentException(
                        "Panjang raster tidak sesuai: ${rasterData.size} byte (diharapkan $expectedBytes byte untuk ${width}x$height)"
                    )
                }

                ParsedPrintJob(
                    rasterData = rasterData,
                    width = width,
                    height = height,
                    feedLines = feedLines,
                    autoCut = autoCut
                )
            }

            FORMAT_PNG -> {
                val rawBitmap = BitmapFactory.decodeByteArray(decodedPayload, 0, decodedPayload.size)
                    ?: throw IllegalArgumentException("Gagal membaca gambar PNG dari payload")

                var resizedBitmap: Bitmap? = null
                var whiteBgBitmap: Bitmap? = null
                try {
                    val targetWidth = widthParam?.takeIf { it > 0 && it <= MAX_BITMAP_WIDTH_PX }
                    val sizedBitmap = if (targetWidth != null && rawBitmap.width != targetWidth) {
                        resizedBitmap = ImageDithering.resizeBitmap(rawBitmap, targetWidth)
                        resizedBitmap
                    } else {
                        rawBitmap
                    }

                    val finalBitmap = if (sizedBitmap.hasAlpha()) {
                        whiteBgBitmap = ImageDithering.ensureWhiteBackground(sizedBitmap)
                        whiteBgBitmap
                    } else {
                        sizedBitmap
                    }

                    val thermalData = ImageDithering.bitmapToThermalFormat(
                        bitmap = finalBitmap,
                        dither = false,
                        threshold = PNG_THRESHOLD
                    )

                    ParsedPrintJob(
                        rasterData = thermalData.data,
                        width = thermalData.width,
                        height = thermalData.height,
                        feedLines = feedLines,
                        autoCut = autoCut
                    )
                } finally {
                    whiteBgBitmap?.takeIf { !it.isRecycled }?.recycle()
                    resizedBitmap?.takeIf { !it.isRecycled }?.recycle()
                    if (!rawBitmap.isRecycled) rawBitmap.recycle()
                }
            }

            else -> throw IllegalArgumentException("Format 'fmt' tidak didukung: $fmt (gunakan raster_gz atau png)")
        }
    }

    private fun gunzipWithLimit(compressed: ByteArray, maxBytes: Int): ByteArray {
        return try {
            ByteArrayInputStream(compressed).use { bais ->
                GZIPInputStream(bais).use { gzis ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    var total = 0
                    while (true) {
                        val read = gzis.read(buffer)
                        if (read == -1) break
                        total += read
                        if (total > maxBytes) {
                            throw IllegalArgumentException("Hasil dekompresi GZIP melebihi batas 2 MB")
                        }
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("Gagal dekompresi GZIP: ${e.message ?: "data rusak"}")
        }
    }
}
