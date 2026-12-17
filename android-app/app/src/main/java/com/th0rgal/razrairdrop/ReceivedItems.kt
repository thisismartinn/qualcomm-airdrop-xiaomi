package com.th0rgal.razrairdrop

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One file (or folder) that arrived over AirDrop, as recorded by airdropd in received.tsv. */
data class ReceivedItem(val timeSec: Long, val sender: String, val path: String, val size: Long) {
    val name: String get() = path.substringAfterLast('/')
    val dir: String get() = path.substringBeforeLast('/', "")
    val isVideo: Boolean get() = name.substringAfterLast('.', "").lowercase() in VIDEO_EXT
    val isImage: Boolean get() = AirDropThumb.isImageName(name)

    companion object {
        val VIDEO_EXT = setOf("mp4", "mov", "m4v", "3gp", "mkv", "webm", "avi")
    }
}

object ReceivedItems {
    private const val TSV_PATH = "/data/user/0/com.th0rgal.razrairdrop/no_backup/awdl/received.tsv"
    private const val MAX_VIDEO_COPY_BYTES = 150L * 1024 * 1024
    private val copyLock = Mutex()

    /** Newest first, duplicates by path dropped. Mirrored privately into app no_backup dir by airdropd. */
    fun load(limit: Int = 24): List<ReceivedItem> {
        val f = File(TSV_PATH)
        if (!f.isFile || !f.canRead()) return emptyList()
        return runCatching {
            f.readLines().mapNotNull { line ->
                val p = line.split('\t')
                if (p.size < 4) return@mapNotNull null
                ReceivedItem(p[0].toLongOrNull() ?: return@mapNotNull null, p[1], p[2], p[3].toLongOrNull() ?: 0L)
            }.asReversed().distinctBy { it.path }.take(limit)
        }.getOrDefault(emptyList())
    }

    private fun key(item: ReceivedItem): String =
        MessageDigest.getInstance("SHA-1").digest("${item.path}|${item.size}".toByteArray())
            .joinToString("") { "%02x".format(it) }

    /**
     * A small preview of [item], cached on disk. The app has no storage permission, so the file is
     * read through root: photos are copied and downscaled, videos get their first frame. Returns
     * null for other file types or when the file can't be read.
     */
    suspend fun thumbnail(context: Context, item: ReceivedItem): Bitmap? = withContext(Dispatchers.IO) {
        if (!item.isImage && !item.isVideo) return@withContext null
        val dir = File(context.cacheDir, "rx-thumbs").apply { mkdirs() }
        val cached = File(dir, key(item) + ".jpg")
        if (cached.isFile) return@withContext AirDropThumb.load(cached.absolutePath, 256)
        if (item.isVideo && item.size > MAX_VIDEO_COPY_BYTES) return@withContext null
        copyLock.withLock {
            if (cached.isFile) return@withLock AirDropThumb.load(cached.absolutePath, 256)
            val tmp = File(context.cacheDir, "rx-thumb-src.bin")
            try {
                if (!AirDropController.copyForPreview(item.path, tmp)) return@withLock null
                val bmp: Bitmap? = if (item.isImage) {
                    AirDropThumb.load(tmp.absolutePath, 256)
                } else {
                    runCatching {
                        val r = MediaMetadataRetriever()
                        try {
                            r.setDataSource(tmp.absolutePath)
                            r.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        } finally {
                            runCatching { r.release() }
                        }
                    }.getOrNull()?.let { frame ->
                        val s = 256f / maxOf(frame.width, frame.height)
                        if (s < 1f) Bitmap.createScaledBitmap(frame, (frame.width * s).toInt().coerceAtLeast(1), (frame.height * s).toInt().coerceAtLeast(1), true) else frame
                    }
                }
                bmp?.also { b -> runCatching { cached.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 80, it) } } }
            } finally {
                tmp.delete()
            }
        }
    }
}
