package com.rawthermal.app.printservice

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.util.Log
import java.io.Closeable

class ThermalPdfRenderer(
    private val fileDescriptor: ParcelFileDescriptor
) : Closeable {
    private val renderer: PdfRenderer = PdfRenderer(fileDescriptor)

    companion object {
        private const val TAG = "ThermalPdfRenderer"
    }

    val pageCount: Int
        get() = renderer.pageCount

    fun renderPage(pageIndex: Int, targetWidth: Int): Bitmap {
        if (pageIndex < 0 || pageIndex >= pageCount) {
            throw IllegalArgumentException("Page index $pageIndex out of range (0-${pageCount - 1})")
        }

        val page = renderer.openPage(pageIndex)

        try {
            val renderWidth = targetWidth * 2
            val aspectRatio = page.height.toFloat() / page.width.toFloat()
            val renderHeight = (renderWidth * aspectRatio).toInt().coerceAtLeast(1)

            val rawBitmap = Bitmap.createBitmap(renderWidth, renderHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(rawBitmap)
            canvas.drawColor(Color.WHITE)

            page.render(rawBitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

            val trimmed = trimHorizontalWhitespace(rawBitmap)
            if (trimmed !== rawBitmap) {
                rawBitmap.recycle()
            }

            val finalHeight = (targetWidth * (trimmed.height.toFloat() / trimmed.width.toFloat())).toInt().coerceAtLeast(1)
            val finalBitmap = if (trimmed.width != targetWidth) {
                val scaled = Bitmap.createScaledBitmap(trimmed, targetWidth, finalHeight, true)
                trimmed.recycle()
                scaled
            } else {
                trimmed
            }

            Log.d(TAG, "Page $pageIndex rendered at ${finalBitmap.width}x${finalBitmap.height}")
            return finalBitmap
        } finally {
            page.close()
        }
    }

    private fun trimHorizontalWhitespace(bitmap: Bitmap): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        var minX = w
        var maxX = -1

        for (y in 0 until h) {
            val rowOffset = y * w
            for (x in 0 until w) {
                val c = pixels[rowOffset + x]
                if (Color.red(c) < 245 || Color.green(c) < 245 || Color.blue(c) < 245) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                }
            }
        }

        if (maxX <= minX) return bitmap

        val pad = 4
        val cropLeft = (minX - pad).coerceAtLeast(0)
        val cropRight = (maxX + pad).coerceAtMost(w - 1)
        val cropWidth = cropRight - cropLeft + 1

        if (cropWidth >= (w * 0.96f).toInt()) return bitmap

        return Bitmap.createBitmap(bitmap, cropLeft, 0, cropWidth, h)
    }

    fun renderPageToThermal(pageIndex: Int, targetWidth: Int): ThermalImageData {
        val bitmap = renderPage(pageIndex, targetWidth)
        try {
            return ImageDithering.bitmapToThermalFormat(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    override fun close() {
        try {
            renderer.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing renderer: ${e.message}")
        }

        try {
            fileDescriptor.close()
        } catch (e: Exception) {
            Log.w(TAG, "Error closing file descriptor: ${e.message}")
        }
    }
}