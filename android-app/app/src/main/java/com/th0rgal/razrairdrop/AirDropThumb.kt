package com.th0rgal.razrairdrop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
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

    /** Decode an image or extract a video frame from a content/file URI (works with FileProvider too). */
    fun loadUri(context: android.content.Context, uri: android.net.Uri, maxPx: Int = 512): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                context.contentResolver.loadThumbnail(uri, android.util.Size(maxPx, maxPx), null)
            }.getOrNull()?.let { return it }
        }
        val mime = runCatching { context.contentResolver.getType(uri).orEmpty() }.getOrDefault("")
        if (mime.startsWith("image/") || mime.isEmpty()) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth > 0 && bounds.outHeight > 0) {
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxPx) sample *= 2
                    context.contentResolver.openInputStream(uri)?.use {
                        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                    }
                } else null
            }.getOrNull()?.let { return it }
        }
        if (mime.startsWith("video/") || mime.isEmpty() || mime == "application/octet-stream") {
            runCatching {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(context, uri)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        mmr.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxPx, maxPx)
                    } else {
                        mmr.frameAtTime
                    }
                } finally {
                    runCatching { mmr.release() }
                }
            }.getOrNull()?.let { return it }
        }
        return null
    }

    /** Decode an image or extract a video frame from a local file path. Null if unsupported/unreadable. */
    fun loadMedia(path: String?, maxPx: Int = 512): Bitmap? {
        if (path.isNullOrBlank()) return null
        load(path, maxPx)?.let { return it }
        val f = File(path)
        if (!f.isFile || !f.canRead()) return null
        return runCatching {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(path)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                    mmr.getScaledFrameAtTime(-1L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, maxPx, maxPx)
                } else {
                    mmr.frameAtTime
                }
            } finally {
                runCatching { mmr.release() }
            }
        }.getOrNull()
    }

    /** Write a small JPEG (<= ~150 KB) of [srcPath] (image or video) to [outPath] for use as the transfer's FileIcon. */
    fun writeSendIcon(srcPath: String, outPath: String, sidePx: Int = 512): Boolean {
        val bmp = loadMedia(srcPath, sidePx * 2) ?: return false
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
            val dst = File(outPath)
            dst.delete()
            dst.writeBytes(bytes)
            true
        }.getOrDefault(false)
    }

    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "heic", "heif", "gif", "webp", "bmp")

    fun isImageName(name: String) = name.substringAfterLast('.', "").lowercase() in IMAGE_EXT
}
