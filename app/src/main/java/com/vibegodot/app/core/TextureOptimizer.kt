package com.vibegodot.app.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Pure-Android texture resizer/compressor used by `upload_asset(optimize=true)` to shrink
 * large PNG/JPG textures before packing into `project.pck`, cutting VRAM and startup decode cost.
 */
object TextureOptimizer {

    data class OptimizeResult(
        val bytes: ByteArray,
        val optimized: Boolean,
        val originalWidth: Int,
        val originalHeight: Int,
        val finalWidth: Int,
        val finalHeight: Int,
        val originalBytes: Int,
        val finalBytes: Int,
        val format: String
    )

    fun isImagePath(path: String): Boolean {
        val lower = path.lowercase()
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
    }

    fun optimize(
        rawBytes: ByteArray,
        path: String,
        maxSize: Int = 512,
        jpegQuality: Int = 86
    ): OptimizeResult {
        val clampedMax = maxSize.coerceIn(128, 2048)
        val clampedQuality = jpegQuality.coerceIn(40, 98)
        val lower = path.lowercase()
        val isPng = lower.endsWith(".png")

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        val origW = bounds.outWidth
        val origH = bounds.outHeight
        if (origW <= 0 || origH <= 0) {
            return OptimizeResult(rawBytes, false, 0, 0, 0, 0, rawBytes.size, rawBytes.size, "raw")
        }

        // Subsample decode to avoid OOM spikes on large source textures
        var sample = 1
        while (max(origW / sample, origH / sample) > clampedMax * 2) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = if (isPng) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
            ?: return OptimizeResult(rawBytes, false, origW, origH, origW, origH, rawBytes.size, rawBytes.size, "raw")

        val largest = max(decoded.width, decoded.height)
        val scaled = if (largest > clampedMax) {
            val scale = clampedMax.toFloat() / largest.toFloat()
            val targetW = (decoded.width * scale).roundToInt().coerceAtLeast(1)
            val targetH = (decoded.height * scale).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(decoded, targetW, targetH, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        val finalW = scaled.width
        val finalH = scaled.height
        val keepPng = isPng && scaled.hasAlpha()
        val out = ByteArrayOutputStream(rawBytes.size.coerceAtMost(256 * 1024))
        val format = if (keepPng) {
            scaled.compress(Bitmap.CompressFormat.PNG, 100, out)
            "png"
        } else {
            scaled.compress(Bitmap.CompressFormat.JPEG, clampedQuality, out)
            "jpeg"
        }
        scaled.recycle()

        val resultBytes = out.toByteArray()
        val keepOriginal = resultBytes.isEmpty() || (finalW == origW && finalH == origH && resultBytes.size >= rawBytes.size)
        return if (keepOriginal) {
            OptimizeResult(rawBytes, false, origW, origH, origW, origH, rawBytes.size, rawBytes.size, format)
        } else {
            OptimizeResult(resultBytes, true, origW, origH, finalW, finalH, rawBytes.size, resultBytes.size, format)
        }
    }
}
