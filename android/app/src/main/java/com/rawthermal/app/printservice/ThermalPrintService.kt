package com.rawthermal.app.printservice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.ParcelFileDescriptor
import android.print.PrinterId
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.rawthermal.app.MainActivity
import com.rawthermal.app.R
import com.rawthermal.app.bluetooth.BluetoothPrinterManager
import com.rawthermal.app.config.PendingPrintJob
import com.rawthermal.app.config.PrinterConfig
import com.rawthermal.app.config.PrinterConfigManager
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream

/**
 * Android Print Service for thermal printers
 *
 * This service allows printing from any Android app to a configured thermal printer.
 * It receives print jobs from the Android print framework, renders them to bitmap,
 * converts to thermal format, and sends via Bluetooth.
 */
class ThermalPrintService : PrintService() {

    companion object {
        private const val TAG = "ThermalPrintService"

        // Paper width in dots (8 dots/mm for 203 DPI printers)
        private const val PAPER_WIDTH_58MM = 384  // 48mm printable * 8 dots/mm
        private const val PAPER_WIDTH_80MM = 576  // 72mm printable * 8 dots/mm

        const val NOTIFICATION_CHANNEL_ID = "pending_print_jobs"
        const val NOTIFICATION_ID_PENDING_JOB = 2001

        fun cancelPendingJobNotification(context: Context) {
            try {
                NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID_PENDING_JOB)
            } catch (e: Exception) {
                Log.w(TAG, "Failed to cancel pending job notification: ${e.message}")
            }
        }
    }

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private lateinit var configManager: PrinterConfigManager
    private val bluetoothManager by lazy { BluetoothPrinterManager(this) }

    override fun onCreate() {
        super.onCreate()
        configManager = PrinterConfigManager(this)
        Log.d(TAG, "ThermalPrintService created")
    }

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession {
        Log.d(TAG, "Creating printer discovery session")
        return ThermalPrinterDiscoverySession(this, configManager)
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        Log.d(TAG, "Cancel requested for job: ${printJob.id}")
        printJob.cancel()
    }

    override fun onPrintJobQueued(printJob: PrintJob) {
        Log.d(TAG, "Print job queued: ${printJob.id}")

        scope.launch {
            val currentPrinter = configManager.getCurrentPrinter()
            val isClassicPrinter = currentPrinter != null &&
                currentPrinter.transport.equals("classic", ignoreCase = true)

            if (isClassicPrinter && currentPrinter != null) {
                // Classic SPP printer is configured - print directly via coordinated shared RFCOMM socket
                processPrintJob(printJob, currentPrinter)
            } else {
                // Either no printer is configured OR the configured printer uses BLE (which this
                // Classic-only native manager cannot drive). Queue for WebView printing instead.
                val reason = if (currentPrinter == null) {
                    "No printer configured"
                } else {
                    "BLE printer '${currentPrinter.name}' requires WebView transport"
                }
                Log.d(TAG, "Routing job ${printJob.id} to pending queue: $reason")
                val saved = savePendingJob(printJob)
                if (saved) {
                    openAppForPrinterSetup(printJob.info.label)
                }
            }
        }
    }

    /**
     * Save print job to pending queue and block it.
     * Returns true if the document was persisted and queued successfully.
     */
    private suspend fun savePendingJob(printJob: PrintJob): Boolean {
        return try {
            // Get PrintJob info on main thread
            val jobId = printJob.id.toString()
            val jobTitle = printJob.info.label ?: "Print Job"
            val document = printJob.document
            val fd = document.data

            if (fd == null) {
                Log.e(TAG, "No document data to save")
                printJob.fail("No document data")
                return false
            }

            // Do file IO on IO dispatcher
            val tempFilePath = withContext(Dispatchers.IO) {
                val tempFile = File(cacheDir, "pending_job_${jobId}.pdf")
                fd.use { pfd ->
                    val inputStream = android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd)
                    FileOutputStream(tempFile).use { outputStream ->
                        inputStream.copyTo(outputStream)
                    }
                }
                tempFile.absolutePath
            }

            // Save job metadata
            val pendingJob = PendingPrintJob(
                id = jobId,
                documentPath = tempFilePath,
                timestamp = System.currentTimeMillis(),
                title = jobTitle
            )
            configManager.savePendingJob(pendingJob)

            Log.d(TAG, "Saved pending job: ${pendingJob.id} to ${pendingJob.documentPath}")

            // Block the job (keeps it in queue without failing) - must be on main thread
            printJob.block("Waiting for printer setup")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save pending job: ${e.message}", e)
            printJob.fail("Failed to queue job: ${e.message ?: "Unknown error"}")
            false
        }
    }

    /**
     * Ensure notification channel exists and post a high-priority notification so Android 10+
     * / HyperOS Background Activity Launch restrictions never leave a queued receipt silent.
     */
    private fun showPendingJobNotification(jobTitle: String?, pendingIntent: PendingIntent) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    NOTIFICATION_CHANNEL_ID,
                    "Antrean Cetak Thermal",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Notifikasi saat struk menunggu dicetak oleh Raw Thermal"
                    enableVibration(true)
                }
                val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                manager?.createNotificationChannel(channel)
            }

            val contentText = "Struk siap dicetak — Ketuk untuk mencetak"
            val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_print_service)
                .setContentTitle("Raw Thermal")
                .setContentText(contentText)
                .setStyle(
                    NotificationCompat.BigTextStyle().bigText(
                        if (!jobTitle.isNullOrBlank()) "$contentText\n$jobTitle" else contentText
                    )
                )
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)

            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID_PENDING_JOB, builder.build())
            Log.d(TAG, "Posted high-priority pending print job notification")
        } catch (e: SecurityException) {
            Log.w(TAG, "POST_NOTIFICATIONS permission missing; cannot show notification: ${e.message}")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to post pending job notification: ${e.message}", e)
        }
    }

    /**
     * Open the app for printer setup / pending job printing, guarded against BAL restrictions.
     */
    private fun openAppForPrinterSetup(jobTitle: String? = null) {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("action", "SETUP_PRINTER_FOR_PRINT")
        }

        val pendingIntentFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingIntent = PendingIntent.getActivity(this, 0, intent, pendingIntentFlags)

        // Always show a high-priority tappable notification so users on Android 10+/HyperOS
        // can launch printing even when background activity launch is blocked silently.
        showPendingJobNotification(jobTitle, pendingIntent)

        try {
            startActivity(intent)
            Log.d(TAG, "Opened app for printer setup")
        } catch (e: Exception) {
            Log.w(TAG, "Background activity launch blocked/failed; user can tap notification: ${e.message}")
        }
    }

    /**
     * Process a queued print job with a configured Classic Bluetooth printer.
     */
    private suspend fun processPrintJob(printJob: PrintJob, printerConfig: PrinterConfig) {
        // Get PrintJob info on main thread
        val jobId = printJob.id.toString()
        Log.d(TAG, "Processing print job: $jobId")

        // Start the job - must be on main thread
        printJob.start()

        try {
            val settings = configManager.getAppSettings()

            // Respect the selected thermal media size in Android Print Spooler when present,
            // otherwise fall back to saved settings / printer width.
            val selectedMediaId = printJob.info.attributes?.mediaSize?.id
            val paperWidthMm = when (selectedMediaId) {
                "THERMAL_58MM" -> 58
                "THERMAL_80MM" -> 80
                else -> if (settings.defaultPaperWidth == 80 || printerConfig.paperWidth == 80) {
                    settings.defaultPaperWidth
                } else {
                    58
                }
            }
            val paperWidth = if (paperWidthMm == 80) PAPER_WIDTH_80MM else PAPER_WIDTH_58MM

            Log.d(TAG, "Using printer: ${printerConfig.name} (${printerConfig.address}), paper width: ${paperWidthMm}mm ($paperWidth dots)")

            // Get document data on main thread
            val document = printJob.document
            val fd = document.data
                ?: throw Exception("No document data available")

            // Do all IO operations on IO dispatcher, always closing descriptors and cleaning up temp file.
            withContext(Dispatchers.IO) {
                val tempFile = File(cacheDir, "active_print_${jobId}.pdf")
                try {
                    // Copy the non-seekable Print Spooler pipe FD to a seekable temp file in cacheDir
                    // before passing it to PdfRenderer.
                    fd.use { pfd ->
                        if (!bluetoothManager.isBluetoothEnabled()) {
                            throw Exception("Bluetooth is disabled. Turn on Bluetooth and try again.")
                        }

                        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { inputStream ->
                            FileOutputStream(tempFile).use { outputStream ->
                                inputStream.copyTo(outputStream)
                            }
                        }
                    }

                    // Render PDF to ESC/POS chunks first or inside connection lock.
                    // Keeping rendering before taking the socket lock reduces RFCOMM hold time.
                    val encodedPages = mutableListOf<ByteArray>()
                    ParcelFileDescriptor.open(tempFile, ParcelFileDescriptor.MODE_READ_ONLY).use { seekableFd ->
                        ThermalPdfRenderer(seekableFd).use { pdfRenderer ->
                            val count = pdfRenderer.pageCount
                            Log.d(TAG, "PDF has $count pages")
                            if (count <= 0) {
                                throw Exception("PDF document has no printable pages")
                            }

                            for (pageIndex in 0 until count) {
                                Log.d(TAG, "Rendering page ${pageIndex + 1}/$count")
                                val thermalData = pdfRenderer.renderPageToThermal(pageIndex, paperWidth)
                                val encoder = EscPosEncoder()
                                    .initialize()
                                    .image(thermalData.data, thermalData.width, thermalData.height)
                                    .feed(settings.feedLinesAfterPrint)

                                if (settings.autoCut && pageIndex < count - 1) {
                                    encoder.cut()
                                }
                                encodedPages.add(encoder.encode())
                            }
                        }
                    }

                    val finalCutBytes = if (settings.autoCut) {
                        EscPosEncoder().feed(2).cut().encode()
                    } else {
                        null
                    }

                    // Send over coordinated shared RFCOMM socket (reuses UI socket if already open)
                    bluetoothManager.withPrintConnection(printerConfig.address) { write ->
                        for ((index, pageBytes) in encodedPages.withIndex()) {
                            Log.d(TAG, "Sending page ${index + 1}/${encodedPages.size} (${pageBytes.size} bytes)")
                            write(pageBytes).getOrThrow()

                            if (index < encodedPages.size - 1) {
                                delay(500)
                            }
                        }

                        if (finalCutBytes != null) {
                            write(finalCutBytes).getOrThrow()
                        }
                    }.getOrThrow()
                } finally {
                    if (tempFile.exists() && !tempFile.delete()) {
                        Log.w(TAG, "Failed to delete temp print file: ${tempFile.absolutePath}")
                    }
                }
            }

            Log.d(TAG, "Print job $jobId completed successfully")
            withContext(Dispatchers.Main) {
                printJob.complete()
            }

        } catch (e: Exception) {
            val reason = e.message?.takeIf { it.isNotBlank() } ?: "Thermal print failed"
            Log.e(TAG, "Print job $jobId failed: $reason", e)
            withContext(Dispatchers.Main) {
                printJob.fail(reason)
            }
        }
    }

    /**
     * Find printer configuration by PrinterId
     */
    private fun findPrinterConfig(printerId: PrinterId): com.rawthermal.app.config.PrinterConfig? {
        val localId = printerId.localId
        return configManager.getSavedPrinters().find { it.id == localId }
    }

    override fun onDestroy() {
        Log.d(TAG, "ThermalPrintService destroyed")
        scope.cancel()
        // Do NOT tear down BluetoothPrinterManager's shared socket here: it may belong to the
        // foreground BluetoothClassicPlugin UI session. Temporary print connections are always
        // closed inside withPrintConnection()'s finally block.
        super.onDestroy()
    }
}
