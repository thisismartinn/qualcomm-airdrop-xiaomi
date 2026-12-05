package com.th0rgal.razrairdrop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/** Thumbnail helpers for AirDrop notifications (receive preview, send icon). All best-effort. */
object AirDropThumb {
    /** Decode an image file, downsampled so its longest side is about [maxPx]. Null if unreadable or not decodable. */
    fun load(path: String?, maxPx: Int = 512): Bitmap? {
        if (path.isNullOrBlank()) return null
        val f = File(path)
        if (!f.isFile || !f.canRead()) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
            BitmapFactory.decodeFile(path, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()
    }

    /** Write a small JPEG (<= ~150 KB) of [srcPath] to [outPath] for use as the transfer's FileIcon. */
    fun writeSendIcon(srcPath: String, outPath: String, sidePx: Int = 192): Boolean {
        val bmp = load(srcPath, sidePx * 2) ?: return false
        return runCatching {
            val scale = sidePx.toFloat() / maxOf(bmp.width, bmp.height)
            val scaled = if (scale < 1f) {
                Bitmap.createScaledBitmap(bmp, (bmp.width * scale).toInt().coerceAtLeast(1), (bmp.height * scale).toInt().coerceAtLeast(1), true)
            } else bmp
            var q = 80
            var bytes: ByteArray
            do {
                val bos = java.io.ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, q, bos)
                bytes = bos.toByteArray()
                q -= 15
            } while (bytes.size > 150_000 && q > 20)
            File(outPath).writeBytes(bytes)
            true
        }.getOrDefault(false)
    }

    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "heic", "heif", "gif", "webp", "bmp")

    fun isImageName(name: String) = name.substringAfterLast('.', "").lowercase() in IMAGE_EXT
}
