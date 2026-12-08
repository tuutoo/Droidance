// SPDX-FileCopyrightText: 2026 YBBLab
// SPDX-License-Identifier: Apache-2.0

package com.droidance.core.device.tools.observe

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

object VisionFrameScaler {
    data class Config(
        val maxLongEdge: Int,
        val maxPixels: Int,
        val jpegQuality: Int
    )

    data class ScaledFrame(
        val base64Jpeg: String,
        val width: Int,
        val height: Int,
        val scale: Float,
        val physicalWidth: Int,
        val physicalHeight: Int,
        val byteCount: Int,
        val jpegBytes: ByteArray? = null
    ) {
        val modelSize: Pair<Int, Int> get() = width to height
        val physicalSize: Pair<Int, Int> get() = physicalWidth to physicalHeight

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is ScaledFrame) return false
            return base64Jpeg == other.base64Jpeg &&
                width == other.width &&
                height == other.height &&
                scale == other.scale &&
                physicalWidth == other.physicalWidth &&
                physicalHeight == other.physicalHeight &&
                byteCount == other.byteCount
        }

        override fun hashCode(): Int {
            var result = base64Jpeg.hashCode()
            result = 31 * result + width
            result = 31 * result + height
            result = 31 * result + scale.hashCode()
            result = 31 * result + physicalWidth
            result = 31 * result + physicalHeight
            result = 31 * result + byteCount
            return result
        }
    }

    fun scale(bytes: ByteArray, config: Config): ScaledFrame? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val physicalWidth = bounds.outWidth
            val physicalHeight = bounds.outHeight
            if (physicalWidth <= 0 || physicalHeight <= 0) return null
            val scale = computeScale(physicalWidth, physicalHeight, config)
            val (targetWidth, targetHeight) = targetSize(physicalWidth, physicalHeight, scale)
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(physicalWidth, physicalHeight, targetWidth, targetHeight)
            }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions) ?: return null
            val scaled = if (decoded.width == targetWidth && decoded.height == targetHeight) {
                decoded
            } else {
                Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true).also {
                    decoded.recycle()
                }
            }
            val output = ByteArrayOutputStream(65536)
            scaled.compress(
                Bitmap.CompressFormat.JPEG,
                config.jpegQuality.coerceIn(1, 100),
                output
            )
            scaled.recycle()
            val jpeg = output.toByteArray()
            ScaledFrame(
                base64Jpeg = Base64.encodeToString(jpeg, Base64.NO_WRAP),
                width = targetWidth,
                height = targetHeight,
                scale = scale,
                physicalWidth = physicalWidth,
                physicalHeight = physicalHeight,
                byteCount = jpeg.size,
                jpegBytes = jpeg
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Largest power-of-two subsampling factor that never undershoots the target dimensions. */
    fun computeInSampleSize(physicalWidth: Int, physicalHeight: Int, targetWidth: Int, targetHeight: Int): Int {
        if (physicalWidth <= 0 || physicalHeight <= 0 || targetWidth <= 0 || targetHeight <= 0) return 1
        var sampleSize = 1
        while (physicalWidth / (sampleSize * 2) >= targetWidth &&
            physicalHeight / (sampleSize * 2) >= targetHeight) {
            sampleSize *= 2
        }
        return sampleSize
    }

    fun computeScale(width: Int, height: Int, config: Config): Float {
        if (width <= 0 || height <= 0) return 1f
        if (config.maxLongEdge <= 0 || config.maxPixels <= 0) return 1f
        val longEdge = max(width, height).toDouble()
        val pixels = width.toDouble() * height.toDouble()
        val longEdgeScale = config.maxLongEdge.toDouble() / longEdge
        val pixelScale = sqrt(config.maxPixels.toDouble() / pixels)
        return minOf(1.0, longEdgeScale, pixelScale).coerceAtLeast(0.01).toFloat()
    }

    fun targetSize(width: Int, height: Int, scale: Float): Pair<Int, Int> {
        val effectiveScale = scale.takeIf { it > 0f } ?: 1f
        return max(1, (width * effectiveScale).roundToInt()) to
            max(1, (height * effectiveScale).roundToInt())
    }

}
