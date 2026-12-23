package org.hdhmc.cardpinner.art

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Bitmap work for card faces: bounded decode, downscale and WebP re-encode. */
object CardArtCodec {
    /** Width and height of an encoded image, or null when it is not a decodable image. */
    fun bounds(bytes: ByteArray): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        return if (options.outWidth > 0 && options.outHeight > 0) options.outWidth to options.outHeight else null
    }

    fun isAcceptable(bytes: ByteArray): Boolean {
        val (width, height) = bounds(bytes) ?: return false
        return width <= CardArtFiles.MAX_ACCEPTED_EDGE_PX && height <= CardArtFiles.MAX_ACCEPTED_EDGE_PX
    }

    /**
     * Re-encodes a cached card face as WebP no larger than [CardArtFiles.MAX_EDGE_PX] on its long
     * edge. Returns null when the source cannot be decoded or does not fit the transfer limit.
     */
    fun encodeForTransfer(source: ByteArray): ByteArray? {
        val (width, height) = bounds(source) ?: return null
        var sample = 1
        while (max(width, height) / (sample * 2) >= CardArtFiles.MAX_EDGE_PX) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(source, 0, source.size,
            BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val longEdge = max(decoded.width, decoded.height)
        val bitmap = if (longEdge > CardArtFiles.MAX_EDGE_PX) {
            val scale = CardArtFiles.MAX_EDGE_PX.toFloat() / longEdge
            decoded.scale((decoded.width * scale).roundToInt().coerceAtLeast(1),
                (decoded.height * scale).roundToInt().coerceAtLeast(1))
                .also { if (it !== decoded) decoded.recycle() }
        } else decoded
        try {
            for (quality in intArrayOf(90, 75, 60)) {
                val out = ByteArrayOutputStream()
                if (!bitmap.compress(webpFormat(), quality, out)) return null
                val bytes = out.toByteArray()
                if (bytes.size <= CardArtFiles.MAX_TRANSFER_BYTES) return bytes
            }
            return null
        } finally {
            bitmap.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun webpFormat(): Bitmap.CompressFormat =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Bitmap.CompressFormat.WEBP_LOSSY
        else Bitmap.CompressFormat.WEBP
}
