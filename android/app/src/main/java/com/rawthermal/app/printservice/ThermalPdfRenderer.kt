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
        private const val WHITE_THRESHOLD = 245
        // Guard against Android Print Spooler's huge continuous-roll page height (100 inches)
        private const val MAX_RENDER_HEIGHT = 12000
        private const val MAX_RENDER_PIXELS = 12_000_000L
        // Keep ~2mm bottom quiet zone / padding at final targetWidth (16 dots at 203 DPI)
        private const val BOTTOM_PADDING_AT_TARGET_WIDTH = 16
        private const val BLANK_PAGE_HEIGHT = 8
    }

    val pageCount: Int
        get() = renderer.pageCount

    fun renderPage(pageIndex: Int, targetWidth: Int): Bitmap {
        if (pageIndex < 0 || pageIndex >= pageCount) {
            throw IllegalArgumentException("Page index $pageIndex out of range (0-${pageCount - 1})")
        }

        val page = renderer.openPage(pageIndex)

        try {
            val aspectRatio = page.height.toFloat() / page.width.toFloat().coerceAtLeast(1f)
            var renderWidth = targetWidth * 2
            var renderHeight = (renderWidth * aspectRatio).toInt().coerceAtLeast(1)

            // Fall back to 1x render width if 2x would exceed safe bitmap memory bounds.
            if (renderHeight > MAX_RENDER_HEIGHT || renderWidth.toLong() * renderHeight.toLong() > MAX_RENDER_PIXELS) {
                renderWidth = targetWidth
                renderHeight = (renderWidth * aspectRatio).toInt()
                    .coerceIn(1, (MAX_RENDER_PIXELS / renderWidth.coerceAtLeast(1)).toInt().coerceAtLeast(1))
            }

            val rawBitmap = Bitmap.createBitmap(renderWidth, renderHeight, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(rawBitmap)
            canvas.drawColor(Color.WHITE)

            page.render(rawBitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

            val bottomPad = if (renderWidth > targetWidth) {
                BOTTOM_PADDING_AT_TARGET_WIDTH * (renderWidth / targetWidth)
            } else {
                BOTTOM_PADDING_AT_TARGET_WIDTH
            }
            val trimmed = trimWhitespace(rawBitmap, bottomPad)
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

            Log.d(TAG, "Page $pageIndex rendered at ${finalBitmap.width}x${finalBitmap.height} (from ${renderWidth}x${renderHeight})")
            return finalBitmap
        } finally {
            page.close()
        }
    }

    /**
     * Trim horizontal margins and trailing bottom whitespace in a single row-by-row pass
     * to avoid allocating a full-image IntArray (critical for long thermal roll pages).
     */
    private fun trimWhitespace(bitmap: Bitmap, bottomPadding: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val rowPixels = IntArray(w)

        var minX = w
        var maxX = -1
        var maxY = -1

        for (y in 0 until h) {
            bitmap.getPixels(rowPixels, 0, w, 0, y, w, 1)
            var rowHasInk = false
            for (x in 0 until w) {
                val c = rowPixels[x]
                if (Color.red(c) < WHITE_THRESHOLD || Color.green(c) < WHITE_THRESHOLD || Color.blue(c) < WHITE_THRESHOLD) {
                    rowHasInk = true
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                }
            }
            if (rowHasInk) {
                maxY = y
            }
        }

        // Completely blank page: crop to a minimal strip so meters of blank paper aren't fed.
        if (maxY < 0 || maxX <= minX) {
            val safeHeight = minOf(h, BLANK_PAGE_HEIGHT)
            return if (safeHeight < h) Bitmap.createBitmap(bitmap, 0, 0, w, safeHeight) else bitmap
        }

        val sidePad = 4
        val tentativeLeft = (minX - sidePad).coerceAtLeast(0)
        val tentativeRight = (maxX + sidePad).coerceAtMost(w - 1)
        val tentativeWidth = tentativeRight - tentativeLeft + 1

        val (cropLeft, cropWidth) = if (tentativeWidth >= (w * 0.96f).toInt()) {
            0 to w
        } else {
            tentativeLeft to tentativeWidth
        }

        val cropHeight = (maxY + 1 + bottomPadding).coerceAtMost(h)

        if (cropLeft == 0 && cropWidth == w && cropHeight == h) {
            return bitmap
        }

        Log.d(TAG, "Trimmed whitespace: ${w}x${h} -> ${cropWidth}x${cropHeight} (last ink y=$maxY)")
        return Bitmap.createBitmap(bitmap, cropLeft, 0, cropWidth, cropHeight)
    }

    fun renderPageToThermal(pageIndex: Int, targetWidth: Int): ThermalImageData {
        val bitmap = renderPage(pageIndex, targetWidth)
        try {
            // Match web path sharpness: no dithering, threshold 175 for crisp receipt text & QR codes.
            return ImageDithering.bitmapToThermalFormat(bitmap, dither = false, threshold = 175f)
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