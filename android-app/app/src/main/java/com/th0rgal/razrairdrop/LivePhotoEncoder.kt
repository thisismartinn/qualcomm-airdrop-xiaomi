package com.th0rgal.razrairdrop

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Converts outgoing Android / Xiaomi Motion Photos (`MVIMG_*.jpg` or any JPEG
 * with Google/Xiaomi MotionPhoto / MicroVideo XMP + embedded MP4) into Apple
 * Live Photo `.pvt` bundles (`com.apple.private.live-photo-bundle`) so iPhones
 * and iPads import them natively as Live Photos over AirDrop.
 *
 * Runs completely in pure Kotlin inside the app sandbox with zero re-encoding
 * of the still JPEG, video stream, or audio stream.
 */
object LivePhotoEncoder {
    private const val TAG = "LivePhotoEncoder"
    private const val PREFS_NAME = "airdrop_prefs"
    private const val KEY_SEND_ENABLED = "send_motion_as_live_photo"

    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)

    private val METADATA_PLIST = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
	<key>PFVideoComplementMetadataVersionKey</key>
	<string>1</string>
</dict>
</plist>
""".toByteArray(Charsets.UTF_8)

    data class OutgoingPrep(
        val paths: List<String>,
        val convertedCount: Int,
        val tempDir: File?,
    )

    private data class MotionPhotoInfo(
        val videoStart: Long,
        val videoLength: Long,
        val presentationTimestampUs: Long,
    )

    private data class JpegSegment(
        val marker: Int,
        val data: ByteArray,
    )

    private data class Mp4Box(
        val type: String,
        val start: Int,
        val headerSize: Int,
        val size: Int,
    ) {
        val dataStart: Int get() = start + headerSize
        val end: Int get() = start + size
    }

    fun isEnabled(ctx: Context): Boolean =
        ctx.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SEND_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SEND_ENABLED, enabled)
            .apply()
    }

    /**
     * Quickly counts how many shared [uris] are Android / Xiaomi Motion Photos by
     * peeking only the JPEG XMP header (<= 512 KB per item, no full file copy).
     */
    fun countMotionPhotos(ctx: Context, uris: List<Uri>): Int {
        var count = 0
        for (uri in uris) {
            if (isMotionPhotoUri(ctx, uri)) count++
        }
        return count
    }

    private fun isMotionPhotoUri(ctx: Context, uri: Uri): Boolean {
        return runCatching {
            val stream = if (uri.scheme == "file" && uri.path != null) {
                FileInputStream(File(uri.path!!))
            } else {
                ctx.contentResolver.openInputStream(uri)
            } ?: return false
            stream.use { input ->
                val maxRead = 512 * 1024
                val buf = ByteArray(maxRead)
                var total = 0
                while (total < maxRead) {
                    val n = input.read(buf, total, maxRead - total)
                    if (n <= 0) break
                    total += n
                    if (total >= 2 && ((buf[0].toInt() and 0xFF) != 0xFF || (buf[1].toInt() and 0xFF) != 0xD8)) {
                        return false
                    }
                }
                if (total < 64) return false
                val head = if (total == buf.size) buf else buf.copyOf(total)
                val xmp = extractXmpString(head) ?: return false
                parseMotionPhotoVideoLength(xmp) > 64L
            }
        }.getOrDefault(false)
    }

    /**
     * Scans outgoing [inputPaths] and converts any Xiaomi / Android Motion Photos
     * into `.pvt` Live Photo bundles placed inside a fresh temp directory under
     * [ctx.cacheDir]. Non-Motion-Photo files are passed through untouched.
     *
     * When [convertOverride] is non-null, it overrides the global preference for
     * this transfer (used by the per-share checkbox in ShareActivity).
     */
    fun prepareOutgoingPaths(
        ctx: Context,
        inputPaths: List<String>,
        convertOverride: Boolean? = null,
    ): OutgoingPrep {
        val shouldConvert = convertOverride ?: isEnabled(ctx)
        if (!shouldConvert || inputPaths.isEmpty()) {
            return OutgoingPrep(inputPaths, 0, null)
        }
        val logFile = File(ctx.applicationContext.filesDir, "motion_photo.log")
        var tempDir: File? = null
        var converted = 0
        val outPaths = ArrayList<String>(inputPaths.size)
        val usedNames = hashSetOf<String>()

        for (path in inputPaths) {
            val file = File(path)
            if (!file.isFile || !isJpegName(file.name)) {
                outPaths += path
                continue
            }
            val info = detectMotionPhoto(file)
            if (info == null) {
                outPaths += path
                continue
            }
            if (tempDir == null) {
                tempDir = File(ctx.cacheDir, "livephoto-out-${System.nanoTime()}").apply { mkdirs() }
            }
            val baseStem = toAppleStem(file.name)
            var stem = baseStem
            var suffix = 2
            while (!usedNames.add(stem.lowercase(Locale.US))) {
                stem = "${baseStem}_$suffix"
                suffix++
            }
            val pvtDir = File(tempDir, "$stem.pvt")
            val ok = convertMotionPhotoToPvt(file, info, pvtDir, stem, logFile)
            if (ok) {
                outPaths += pvtDir.absolutePath
                converted++
            } else {
                runCatching { pvtDir.deleteRecursively() }
                outPaths += path
            }
        }

        if (converted == 0) {
            runCatching { tempDir?.deleteRecursively() }
            return OutgoingPrep(inputPaths, 0, null)
        }
        return OutgoingPrep(outPaths, converted, tempDir)
    }

    /** Converts a single Motion Photo file [srcFile] directly into [pvtDir]. */
    fun convertSingleFileToPvt(srcFile: File, pvtDir: File, logFile: File? = null): Boolean {
        val info = detectMotionPhoto(srcFile) ?: return false
        val stem = toAppleStem(srcFile.name)
        return convertMotionPhotoToPvt(srcFile, info, pvtDir, stem, logFile)
    }

    private fun convertMotionPhotoToPvt(
        srcFile: File,
        info: MotionPhotoInfo,
        pvtDir: File,
        stem: String,
        logFile: File?,
    ): Boolean {
        return try {
            val fileLen = srcFile.length()
            if (info.videoStart <= 64L || info.videoLength < 64L || info.videoStart + info.videoLength > fileLen) {
                return false
            }
            val stillBytes = ByteArray(info.videoStart.toInt())
            val mp4Bytes = ByteArray(info.videoLength.toInt())
            FileInputStream(srcFile).use { fis ->
                readFully(fis, stillBytes)
                readFully(fis, mp4Bytes)
            }

            // Sanity-check embedded MP4 header ('ftyp')
            if (mp4Bytes.size < 16 ||
                mp4Bytes[4] != 'f'.code.toByte() ||
                mp4Bytes[5] != 't'.code.toByte() ||
                mp4Bytes[6] != 'y'.code.toByte() ||
                mp4Bytes[7] != 'p'.code.toByte()
            ) {
                log(logFile, "W", "MotionPhoto ${srcFile.name}: no ftyp at offset ${info.videoStart}")
                return false
            }

            val uuid = UUID.randomUUID().toString().uppercase(Locale.US)
            val liveJpg = injectAppleMakerNoteAndStripMotionXmp(stillBytes, uuid)
            if (liveJpg == null) {
                log(logFile, "W", "MotionPhoto ${srcFile.name}: failed injecting Apple MakerNote")
                return false
            }

            val liveMov = convertMp4ToAppleLiveMov(mp4Bytes, uuid, info.presentationTimestampUs, pvtDir, logFile)
            if (liveMov == null) {
                log(logFile, "W", "MotionPhoto ${srcFile.name}: failed building Apple Live MOV")
                return false
            }

            if (!pvtDir.exists() && !pvtDir.mkdirs()) return false
            File(pvtDir, "$stem.JPG").writeBytes(liveJpg)
            File(pvtDir, "$stem.MOV").writeBytes(liveMov)
            File(pvtDir, "metadata.plist").writeBytes(METADATA_PLIST)

            log(
                logFile,
                "I",
                "Encoded Motion Photo ${srcFile.name} -> ${pvtDir.name} " +
                    "(UUID=$uuid jpg=${liveJpg.size} mov=${liveMov.size} ptsUs=${info.presentationTimestampUs})"
            )
            true
        } catch (t: Throwable) {
            log(logFile, "W", "convertMotionPhotoToPvt failed for ${srcFile.name}: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    // ── Motion Photo Detection ─────────────────────────────────────────────────

    private fun detectMotionPhoto(file: File): MotionPhotoInfo? {
        val len = file.length()
        if (len < 1024L || len > 128L * 1024L * 1024L) return null
        val headSize = minOf(len, 512L * 1024L).toInt()
        val head = ByteArray(headSize)
        FileInputStream(file).use { fis -> readFully(fis, head) }
        if ((head[0].toInt() and 0xFF) != 0xFF || (head[1].toInt() and 0xFF) != 0xD8) return null

        val xmp = extractXmpString(head) ?: return null
        val videoLength = parseMotionPhotoVideoLength(xmp)
        if (videoLength <= 64L || videoLength >= len - 64L) return null

        val ptsUs = Regex("""(?:MotionPhoto|MicroVideo)PresentationTimestampUs\s*=\s*"(-?\d+)"""")
            .find(xmp)
            ?.groupValues?.get(1)
            ?.toLongOrNull()
            ?: -1L

        val videoStart = len - videoLength
        // Verify 'ftyp' at videoStart + 4
        val probe = ByteArray(12)
        FileInputStream(file).use { fis ->
            skipFully(fis, videoStart)
            readFully(fis, probe)
        }
        if (probe[4] != 'f'.code.toByte() ||
            probe[5] != 't'.code.toByte() ||
            probe[6] != 'y'.code.toByte() ||
            probe[7] != 'p'.code.toByte()
        ) {
            return null
        }
        return MotionPhotoInfo(
            videoStart = videoStart,
            videoLength = videoLength,
            presentationTimestampUs = ptsUs,
        )
    }

    private fun parseMotionPhotoVideoLength(xmp: String): Long {
        val isMotionV1 = Regex("""MotionPhoto\s*=\s*"1"""").containsMatchIn(xmp)
        val isMicroVideo = Regex("""MicroVideo\s*=\s*"1"""").containsMatchIn(xmp)
        if (!isMotionV1 && !isMicroVideo) return -1L

        var videoLength = -1L
        if (isMotionV1) {
            val itemTagRe = Regex("""<[^>]*Container:Item\b[^>]*>""", RegexOption.IGNORE_CASE)
            for (m in itemTagRe.findAll(xmp)) {
                val tag = m.value
                if (Regex("""Semantic\s*=\s*"MotionPhoto"""", RegexOption.IGNORE_CASE).containsMatchIn(tag) ||
                    Regex("""Mime\s*=\s*"video/mp4"""", RegexOption.IGNORE_CASE).containsMatchIn(tag)
                ) {
                    val lenMatch = Regex("""Length\s*=\s*"(\d+)"""").find(tag)
                    if (lenMatch != null) {
                        videoLength = lenMatch.groupValues[1].toLongOrNull() ?: -1L
                        break
                    }
                }
            }
            if (videoLength <= 0L) {
                val blockRe = Regex("""<rdf:li\b[^>]*>.*?</rdf:li>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
                for (m in blockRe.findAll(xmp)) {
                    val block = m.value
                    if (block.contains("MotionPhoto", ignoreCase = true) || block.contains("video/mp4", ignoreCase = true)) {
                        val lm = Regex("""Length\s*=\s*"(\d+)"|<[^>]*Length>(\d+)</""").find(block)
                        if (lm != null) {
                            videoLength = (lm.groupValues[1].ifEmpty { lm.groupValues[2] }).toLongOrNull() ?: -1L
                            if (videoLength > 0L) break
                        }
                    }
                }
            }
        }
        if (videoLength <= 0L && isMicroVideo) {
            val om = Regex("""MicroVideoOffset\s*=\s*"(\d+)"""").find(xmp)
            if (om != null) {
                videoLength = om.groupValues[1].toLongOrNull() ?: -1L
            }
        }
        return videoLength
    }

    private fun extractXmpString(jpegHead: ByteArray): String? {
        var pos = 2
        while (pos + 4 <= jpegHead.size) {
            if ((jpegHead[pos].toInt() and 0xFF) != 0xFF) break
            while (pos < jpegHead.size && (jpegHead[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= jpegHead.size) break
            val marker = jpegHead[pos].toInt() and 0xFF
            pos++
            if (marker == 0xDA || marker == 0xD9) break
            if (pos + 2 > jpegHead.size) break
            val segLen = ((jpegHead[pos].toInt() and 0xFF) shl 8) or (jpegHead[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > jpegHead.size) break
            val dataStart = pos + 2
            val dataLen = segLen - 2
            if (marker == 0xE1 && dataLen > XMP_HEADER.size && startsWith(jpegHead, dataStart, XMP_HEADER)) {
                return String(jpegHead, dataStart + XMP_HEADER.size, dataLen - XMP_HEADER.size, Charsets.UTF_8)
            }
            pos += segLen
        }
        return null
    }

    // ── Apple MakerNote (EXIF tag 0x927C -> Apple iOS tag 0x0011 UUID) ─────────

    /**
     * Builds an exact Apple iOS MakerNote binary IFD containing tag `0x0011`
     * (ContentIdentifier = NUL-terminated uppercase UUID), matching Apple's
     * native iOS layout (`"Apple iOS\0\0\x01MM"`, offsets relative to byte 0).
     */
    private fun buildAppleMakerNote(uuid: String): ByteArray {
        val uuidBytes = uuid.toByteArray(Charsets.US_ASCII)
        val asciiLen = uuidBytes.size + 1 // include NUL terminator
        val valueOffset = 14 + 2 + 12 + 4 // header(14) + count(2) + 1 entry(12) + nextIfd(4) = 32
        val totalLen = ((valueOffset + asciiLen) + 1) and 1.inv() // even length
        val out = ByteArray(totalLen)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        // "Apple iOS\0" (10 bytes) + 0x0001 (2 bytes) + "MM" (2 bytes)
        bb.put("Apple iOS".toByteArray(Charsets.US_ASCII))
        bb.put(0.toByte())
        bb.putShort(1)
        bb.put('M'.code.toByte())
        bb.put('M'.code.toByte())
        // IFD entry count = 1
        bb.putShort(1)
        // Tag 0x0011 (17 = ContentIdentifier), type 2 (ASCII), count = 37, offset = 32
        bb.putShort(0x0011)
        bb.putShort(2)
        bb.putInt(asciiLen)
        bb.putInt(valueOffset)
        // Next IFD offset = 0
        bb.putInt(0)
        // ASCII UUID + NUL
        bb.put(uuidBytes)
        bb.put(0.toByte())
        return out
    }

    private fun injectAppleMakerNoteAndStripMotionXmp(jpegBytes: ByteArray, uuid: String): ByteArray? {
        if (jpegBytes.size < 4 ||
            (jpegBytes[0].toInt() and 0xFF) != 0xFF ||
            (jpegBytes[1].toInt() and 0xFF) != 0xD8
        ) {
            return null
        }

        val makerNote = buildAppleMakerNote(uuid)
        val segments = mutableListOf<JpegSegment>()
        var pos = 2
        var scanStart = -1

        while (pos + 2 <= jpegBytes.size) {
            if ((jpegBytes[pos].toInt() and 0xFF) != 0xFF) return null
            while (pos < jpegBytes.size && (jpegBytes[pos].toInt() and 0xFF) == 0xFF) pos++
            if (pos >= jpegBytes.size) return null
            val marker = jpegBytes[pos].toInt() and 0xFF
            pos++
            if (marker == 0xDA) {
                scanStart = pos - 2
                break
            }
            if (marker == 0xD9) {
                scanStart = pos - 2
                break
            }
            if (marker == 0x01 || marker in 0xD0..0xD7) {
                segments += JpegSegment(marker, ByteArray(0))
                continue
            }
            if (pos + 2 > jpegBytes.size) return null
            val segLen = ((jpegBytes[pos].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > jpegBytes.size) return null
            val data = jpegBytes.copyOfRange(pos + 2, pos + segLen)
            segments += JpegSegment(marker, data)
            pos += segLen
        }
        if (scanStart < 0) return null

        val out = ByteArrayOutputStream(jpegBytes.size + 256)
        out.write(0xFF)
        out.write(0xD8)

        var wroteExif = false
        for (seg in segments) {
            // Strip Google/Xiaomi MotionPhoto XMP APP1 so iOS treats the still image cleanly.
            if (seg.marker == 0xE1 &&
                seg.data.size > XMP_HEADER.size &&
                startsWith(seg.data, 0, XMP_HEADER)
            ) {
                val xmpText = String(seg.data, XMP_HEADER.size, seg.data.size - XMP_HEADER.size, Charsets.UTF_8)
                if (xmpText.contains("MotionPhoto", ignoreCase = true) ||
                    xmpText.contains("MicroVideo", ignoreCase = true)
                ) {
                    continue
                }
            }

            if (!wroteExif &&
                seg.marker == 0xE1 &&
                seg.data.size > EXIF_HEADER.size + 8 &&
                startsWith(seg.data, 0, EXIF_HEADER)
            ) {
                val origTiff = seg.data.copyOfRange(EXIF_HEADER.size, seg.data.size)
                val patchedTiff = patchTiffWithMakerNote(origTiff, makerNote) ?: buildMinimalTiffWithMakerNote(makerNote)
                val app1Body = EXIF_HEADER + patchedTiff
                if (app1Body.size + 2 <= 0xFFFF) {
                    writeJpegSegment(out, 0xE1, app1Body)
                    wroteExif = true
                    continue
                }
            }
            writeJpegSegment(out, seg.marker, seg.data)
        }

        if (!wroteExif) {
            // Prepend minimal EXIF APP1 right after SOI by rebuilding cleanly
            val minExif = EXIF_HEADER + buildMinimalTiffWithMakerNote(makerNote)
            val combined = ByteArrayOutputStream(out.size() + minExif.size + 16 + (jpegBytes.size - scanStart))
            combined.write(0xFF)
            combined.write(0xD8)
            writeJpegSegment(combined, 0xE1, minExif)
            val body = out.toByteArray()
            combined.write(body, 2, body.size - 2)
            combined.write(jpegBytes, scanStart, jpegBytes.size - scanStart)
            return combined.toByteArray()
        }

        out.write(jpegBytes, scanStart, jpegBytes.size - scanStart)
        return out.toByteArray()
    }

    private fun writeJpegSegment(out: ByteArrayOutputStream, marker: Int, data: ByteArray) {
        out.write(0xFF)
        out.write(marker)
        if (marker == 0x01 || marker in 0xD0..0xD7) return
        val len = data.size + 2
        out.write((len shr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(data)
    }

    /**
     * Non-destructively appends Apple's MakerNote (`0x927C`) to an existing TIFF
     * EXIF block by appending the MakerNote bytes and an updated ExifIFD copy at
     * the end of the TIFF buffer and updating only the 4-byte ExifIFD pointer in
     * IFD0. All existing EXIF/GPS/Orientation tags and offsets stay intact.
     */
    private fun patchTiffWithMakerNote(origTiff: ByteArray, makerNote: ByteArray): ByteArray? {
        if (origTiff.size < 12) return null
        val order = when {
            origTiff[0] == 'I'.code.toByte() && origTiff[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            origTiff[0] == 'M'.code.toByte() && origTiff[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> return null
        }
        val bb = ByteBuffer.wrap(origTiff).order(order)
        if ((bb.getShort(2).toInt() and 0xFFFF) != 42) return null
        val ifd0Off = bb.getInt(4)
        if (ifd0Off < 8 || ifd0Off + 2 > origTiff.size) return null

        val ifd0Count = bb.getShort(ifd0Off).toInt() and 0xFFFF
        val ifd0EntriesEnd = ifd0Off + 2 + ifd0Count * 12
        if (ifd0EntriesEnd + 4 > origTiff.size) return null

        // Look for ExifIFD pointer tag 0x8769 inside IFD0
        var exifPtrValuePos = -1
        var exifIfdOff = -1
        for (i in 0 until ifd0Count) {
            val ePos = ifd0Off + 2 + i * 12
            val tag = bb.getShort(ePos).toInt() and 0xFFFF
            if (tag == 0x8769) {
                exifPtrValuePos = ePos + 8
                exifIfdOff = bb.getInt(exifPtrValuePos)
                break
            }
        }

        val baseSize = (origTiff.size + 1) and 1.inv()
        val buf = ByteArrayOutputStream(baseSize + 512)
        buf.write(origTiff)
        if (origTiff.size < baseSize) buf.write(0)

        // Append MakerNote bytes
        val makerNoteOff = buf.size()
        buf.write(makerNote)
        if ((buf.size() and 1) != 0) buf.write(0)

        val makerEntry = buildIfdEntry(order, 0x927C, 7, makerNote.size, makerNoteOff)

        if (exifPtrValuePos >= 0 && exifIfdOff >= 8 && exifIfdOff + 2 <= origTiff.size) {
            val exifCount = bb.getShort(exifIfdOff).toInt() and 0xFFFF
            val exifEnd = exifIfdOff + 2 + exifCount * 12
            if (exifEnd + 4 > origTiff.size) return null

            val entries = ArrayList<Pair<Int, ByteArray>>(exifCount + 1)
            for (i in 0 until exifCount) {
                val ePos = exifIfdOff + 2 + i * 12
                val tag = bb.getShort(ePos).toInt() and 0xFFFF
                if (tag == 0x927C) continue // replace existing MakerNote
                entries += tag to origTiff.copyOfRange(ePos, ePos + 12)
            }
            entries += 0x927C to makerEntry
            entries.sortBy { it.first }

            val newExifOff = buf.size()
            val nextExifIfd = bb.getInt(exifEnd)
            buf.write(shortBytes(order, entries.size))
            for ((_, raw) in entries) buf.write(raw)
            buf.write(intBytes(order, nextExifIfd))

            val result = buf.toByteArray()
            if (result.size + EXIF_HEADER.size + 2 > 0xFFFF) return null
            ByteBuffer.wrap(result).order(order).putInt(exifPtrValuePos, newExifOff)
            return result
        } else {
            // No ExifIFD yet: append a 1-entry ExifIFD and an updated IFD0 copy pointing to it
            val newExifOff = buf.size()
            buf.write(shortBytes(order, 1))
            buf.write(makerEntry)
            buf.write(intBytes(order, 0))

            val ifd0Entries = ArrayList<Pair<Int, ByteArray>>(ifd0Count + 1)
            for (i in 0 until ifd0Count) {
                val ePos = ifd0Off + 2 + i * 12
                val tag = bb.getShort(ePos).toInt() and 0xFFFF
                if (tag == 0x8769) continue
                ifd0Entries += tag to origTiff.copyOfRange(ePos, ePos + 12)
            }
            ifd0Entries += 0x8769 to buildIfdEntry(order, 0x8769, 4, 1, newExifOff)
            ifd0Entries.sortBy { it.first }

            val newIfd0Off = buf.size()
            val nextIfd0 = bb.getInt(ifd0EntriesEnd)
            buf.write(shortBytes(order, ifd0Entries.size))
            for ((_, raw) in ifd0Entries) buf.write(raw)
            buf.write(intBytes(order, nextIfd0))

            val result = buf.toByteArray()
            if (result.size + EXIF_HEADER.size + 2 > 0xFFFF) return null
            ByteBuffer.wrap(result).order(order).putInt(4, newIfd0Off)
            return result
        }
    }

    private fun buildMinimalTiffWithMakerNote(makerNote: ByteArray): ByteArray {
        val order = ByteOrder.BIG_ENDIAN
        // TIFF header (8) + IFD0 (2 + 12 + 4 = 18) + ExifIFD (2 + 12 + 4 = 18) + MakerNote
        val ifd0Off = 8
        val exifOff = ifd0Off + 18
        val makerOff = exifOff + 18
        val buf = ByteArrayOutputStream(makerOff + makerNote.size)
        buf.write('M'.code)
        buf.write('M'.code)
        buf.write(shortBytes(order, 42))
        buf.write(intBytes(order, ifd0Off))
        // IFD0: 1 entry (0x8769 ExifIFDPointer -> exifOff)
        buf.write(shortBytes(order, 1))
        buf.write(buildIfdEntry(order, 0x8769, 4, 1, exifOff))
        buf.write(intBytes(order, 0))
        // ExifIFD: 1 entry (0x927C MakerNote -> makerOff)
        buf.write(shortBytes(order, 1))
        buf.write(buildIfdEntry(order, 0x927C, 7, makerNote.size, makerOff))
        buf.write(intBytes(order, 0))
        buf.write(makerNote)
        return buf.toByteArray()
    }

    private fun buildIfdEntry(order: ByteOrder, tag: Int, type: Int, count: Int, valueOrOff: Int): ByteArray {
        val b = ByteArray(12)
        val bb = ByteBuffer.wrap(b).order(order)
        bb.putShort(tag.toShort())
        bb.putShort(type.toShort())
        bb.putInt(count)
        bb.putInt(valueOrOff)
        return b
    }

    private fun shortBytes(order: ByteOrder, v: Int): ByteArray =
        ByteBuffer.allocate(2).order(order).putShort(v.toShort()).array()

    private fun intBytes(order: ByteOrder, v: Int): ByteArray =
        ByteBuffer.allocate(4).order(order).putInt(v).array()

    // ── Zero-Reencode MP4 -> Apple QuickTime Live Photo .MOV ──────────────────

    private data class DecodedPcmAudio(
        val pcm16Le: ByteArray,
        val sampleRate: Int,
        val channels: Int,
        val firstPtsUs: Long,
    )

    /**
     * Decodes the audio track (typically AAC in Android/Xiaomi Motion Photos)
     * into signed 16-bit little-endian PCM so it can be stored as a native
     * Apple QuickTime v2 `lpcm` track inside `.MOV` (matching iPhone Live Photos).
     */
    private fun decodeAudioToPcm16Le(mp4Bytes: ByteArray, workDir: File, logFile: File?): DecodedPcmAudio? {
        if (!workDir.exists()) workDir.mkdirs()
        val tmpMp4 = File(workDir, ".audio_dec_${System.nanoTime()}.mp4")
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        return try {
            tmpMp4.writeBytes(mp4Bytes)
            extractor.setDataSource(tmpMp4.absolutePath)
            var audioIdx = -1
            var audioFmt: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioIdx = i
                    audioFmt = fmt
                    break
                }
            }
            if (audioIdx < 0 || audioFmt == null) {
                log(logFile, "I", "Outgoing MP4 has no audio track")
                return null
            }

            extractor.selectTrack(audioIdx)
            val mime = audioFmt.getString(MediaFormat.KEY_MIME).orEmpty()
            var sampleRate = if (audioFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                audioFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                44_100
            }
            var channels = if (audioFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                audioFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }
            var pcmEncoding = if (audioFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                audioFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            val maxPcmBytes = 4 * 1024 * 1024
            val pcmOut = ByteArrayOutputStream(256 * 1024)
            var firstPtsUs: Long? = null

            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                val readBuf = ByteBuffer.allocate(256 * 1024)
                val tmp = ByteArray(256 * 1024)
                while (pcmOut.size() < maxPcmBytes) {
                    readBuf.clear()
                    val n = extractor.readSampleData(readBuf, 0)
                    if (n < 0) break
                    if (firstPtsUs == null) firstPtsUs = extractor.sampleTime
                    readBuf.limit(n)
                    readBuf.position(0)
                    readBuf.get(tmp, 0, n)
                    appendPcm16(pcmOut, tmp, n, pcmEncoding)
                    extractor.advance()
                }
            } else {
                decoder = MediaCodec.createDecoderByType(mime)
                decoder.configure(audioFmt, null, null, 0)
                decoder.start()
                val info = MediaCodec.BufferInfo()
                var inDone = false
                var outDone = false
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!outDone && System.nanoTime() < deadline && pcmOut.size() < maxPcmBytes) {
                    if (!inDone) {
                        val inIdx = decoder.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)!!
                            inBuf.clear()
                            val n = extractor.readSampleData(inBuf, 0)
                            if (n < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inDone = true
                            } else {
                                val pts = extractor.sampleTime
                                if (firstPtsUs == null) firstPtsUs = pts
                                decoder.queueInputBuffer(inIdx, 0, n, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = decoder.dequeueOutputBuffer(info, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = decoder.outputFormat
                            if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        outIdx >= 0 -> {
                            if (info.size > 0) {
                                val outBuf = decoder.getOutputBuffer(outIdx)!!
                                outBuf.position(info.offset)
                                outBuf.limit(info.offset + info.size)
                                val chunk = ByteArray(info.size)
                                outBuf.get(chunk)
                                appendPcm16(pcmOut, chunk, chunk.size, pcmEncoding)
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                outDone = true
                            }
                        }
                    }
                }
            }

            val rawPcm = pcmOut.toByteArray()
            val frameBytes = maxOf(2, channels * 2)
            val alignedLen = (rawPcm.size / frameBytes) * frameBytes
            if (alignedLen <= 0 || sampleRate <= 0 || channels <= 0) return null
            val pcm = if (alignedLen == rawPcm.size) rawPcm else rawPcm.copyOf(alignedLen)
            log(logFile, "I", "Decoded outgoing $mime -> LPCM v2 (sr=$sampleRate ch=$channels bytes=${pcm.size})")
            DecodedPcmAudio(pcm, sampleRate, channels, (firstPtsUs ?: 0L).coerceAtLeast(0L))
        } catch (t: Throwable) {
            log(logFile, "W", "decodeAudioToPcm16Le failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
            runCatching { tmpMp4.delete() }
        }
    }

    private fun appendPcm16(out: ByteArrayOutputStream, src: ByteArray, len: Int, encoding: Int) {
        when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> out.write(src, 0, len and 1.inv())
            AudioFormat.ENCODING_PCM_8BIT -> {
                for (i in 0 until len) {
                    val s = ((src[i].toInt() and 0xFF) - 128) shl 8
                    out.write(s and 0xFF)
                    out.write((s shr 8) and 0xFF)
                }
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                var i = 0
                while (i + 2 < len) {
                    out.write(src[i + 1].toInt() and 0xFF)
                    out.write(src[i + 2].toInt() and 0xFF)
                    i += 3
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                var i = 0
                while (i + 3 < len) {
                    out.write(src[i + 2].toInt() and 0xFF)
                    out.write(src[i + 3].toInt() and 0xFF)
                    i += 4
                }
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val bb = ByteBuffer.wrap(src, 0, len and 3.inv()).order(ByteOrder.LITTLE_ENDIAN)
                while (bb.remaining() >= 4) {
                    val s = (bb.float.coerceIn(-1f, 1f) * 32767f).toInt()
                    out.write(s and 0xFF)
                    out.write((s shr 8) and 0xFF)
                }
            }
            else -> out.write(src, 0, len and 1.inv())
        }
    }

    /**
     * Converts a standard MP4 clip into an Apple Live Photo QuickTime `.MOV`:
     * - Replaces `ftyp` with QuickTime `qt  ` brand.
     * - Preserves original video media data (`mdat`) verbatim and shifts video `stco`/`co64` offsets.
     * - Replaces ISO-MP4 `mp4a` audio with a native Apple QuickTime v2 `lpcm` (`pcm_s16le`) track
     *   (matching real iPhone Live Photos so iOS Photos plays audio reliably).
     * - Appends a 9-byte `mdat` holding the `mebx` `still-image-time` marker sample.
     * - Appends a `mebx` timed metadata track (`com.apple.quicktime.still-image-time`)
     *   aligned to [presentationTimestampUs] via `edts/elst`.
     * - Appends QuickTime movie-level `moov/meta` (`hdlr=mdta`, `keys`, `ilst`)
     *   holding `com.apple.quicktime.content.identifier` = [uuid].
     */
    private fun convertMp4ToAppleLiveMov(
        mp4: ByteArray,
        uuid: String,
        presentationTimestampUs: Long,
        workDir: File,
        logFile: File?,
    ): ByteArray? {
        val topBoxes = listBoxes(mp4, 0, mp4.size)
        val moovBox = topBoxes.firstOrNull { it.type == "moov" } ?: return null
        val mediaBoxes = topBoxes.filter { it.type != "ftyp" && it.type != "moov" }
        val firstMdat = mediaBoxes.firstOrNull { it.type == "mdat" } ?: return null

        val decodedAudio = decodeAudioToPcm16Le(mp4, workDir, logFile)

        // QuickTime ftyp: 20 bytes
        val qtFtyp = makeBox(
            "ftyp",
            "qt  ".toByteArray(Charsets.US_ASCII) +
                intBytesBE(0x20050300) +
                "qt  ".toByteArray(Charsets.US_ASCII)
        )

        val out = ByteArrayOutputStream(mp4.size + (decodedAudio?.pcm16Le?.size ?: 0) + 4096)
        out.write(qtFtyp)

        // Write all original non-ftyp/non-moov boxes (mdat, free, etc.), tracking the byte shift of mdat
        var newMdatStart = -1
        for (b in mediaBoxes) {
            if (b === firstMdat) newMdatStart = out.size()
            out.write(mp4, b.start, b.size)
        }
        if (newMdatStart < 0) return null
        val offsetDelta = newMdatStart.toLong() - firstMdat.start.toLong()

        // Append native LPCM audio data inside its own mdat box (before moov)
        var pcmDataOffset = -1L
        if (decodedAudio != null) {
            pcmDataOffset = out.size().toLong() + 8L
            out.write(makeBox("mdat", decodedAudio.pcm16Le))
        }

        // Append tiny 9-byte mebx still-image-time sample inside an mdat box
        val mebxSampleOffset = out.size().toLong() + 8L
        val mebxSamplePayload = byteArrayOf(
            0x00, 0x00, 0x00, 0x09, // item size = 9
            0x00, 0x00, 0x00, 0x01, // local_key_id = 1
            0x00,                   // SInt8 = 0 (still image frame marker)
        )
        out.write(makeBox("mdat", mebxSamplePayload))

        // Parse original moov children
        val moovChildren = listBoxes(mp4, moovBox.dataStart, moovBox.end)
        var movieTimescale = 1000L
        var movieDuration = 2000L
        var maxTrackId = 0

        for (child in moovChildren) {
            when (child.type) {
                "mvhd" -> {
                    val ver = mp4[child.dataStart].toInt() and 0xFF
                    val bb = ByteBuffer.wrap(mp4).order(ByteOrder.BIG_ENDIAN)
                    if (ver == 1 && child.size >= child.headerSize + 32) {
                        movieTimescale = bb.getInt(child.dataStart + 20).toLong() and 0xFFFFFFFFL
                        movieDuration = bb.getLong(child.dataStart + 24)
                    } else if (child.size >= child.headerSize + 20) {
                        movieTimescale = bb.getInt(child.dataStart + 12).toLong() and 0xFFFFFFFFL
                        movieDuration = bb.getInt(child.dataStart + 16).toLong() and 0xFFFFFFFFL
                    }
                    if (movieTimescale <= 0L) movieTimescale = 1000L
                }
                "trak" -> {
                    val tkhd = listBoxes(mp4, child.dataStart, child.end).firstOrNull { it.type == "tkhd" }
                    if (tkhd != null) {
                        val ver = mp4[tkhd.dataStart].toInt() and 0xFF
                        val idOff = if (ver == 1) tkhd.dataStart + 20 else tkhd.dataStart + 12
                        if (idOff + 4 <= tkhd.end) {
                            val tid = ByteBuffer.wrap(mp4).order(ByteOrder.BIG_ENDIAN).getInt(idOff)
                            if (tid > maxTrackId) maxTrackId = tid
                        }
                    }
                }
            }
        }

        val newMetaTrackId = maxTrackId + 1
        val nextTrackId = newMetaTrackId + 1
        val videoDurationUs = if (movieTimescale > 0L && movieDuration > 0L) {
            (movieDuration * 1_000_000L) / movieTimescale
        } else {
            2_000_000L
        }
        val stillTimeUs = if (presentationTimestampUs in 0L until videoDurationUs) {
            presentationTimestampUs
        } else {
            videoDurationUs / 2L
        }

        // Rebuild moov body
        val moovOut = ByteArrayOutputStream(moovBox.size + 4096)
        var wroteLpcmTrack = false
        for (child in moovChildren) {
            when (child.type) {
                "meta" -> {
                    // Replace movie-level meta with Apple QuickTime content.identifier meta
                }
                "mvhd" -> {
                    val raw = mp4.copyOfRange(child.start, child.end)
                    val ver = raw[child.headerSize].toInt() and 0xFF
                    val nextIdOff = child.headerSize + if (ver == 1) 108 else 96
                    if (nextIdOff + 4 <= raw.size) {
                        ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN).putInt(nextIdOff, nextTrackId)
                    }
                    moovOut.write(raw)
                }
                "trak" -> {
                    val hType = trackHandlerType(mp4, child)
                    if (hType == "soun" && decodedAudio != null && pcmDataOffset >= 0L) {
                        if (!wroteLpcmTrack) {
                            val origId = trackIdOf(mp4, child) ?: (maxTrackId + 1)
                            moovOut.write(
                                buildQuickTimeLpcmTrack(
                                    trackId = origId,
                                    movieTimescale = movieTimescale,
                                    audio = decodedAudio,
                                    pcmDataOffset = pcmDataOffset,
                                )
                            )
                            wroteLpcmTrack = true
                        }
                    } else {
                        val raw = mp4.copyOfRange(child.start, child.end)
                        if (offsetDelta != 0L) {
                            shiftTrackChunkOffsetsInPlace(raw, 0, raw.size, offsetDelta)
                        }
                        moovOut.write(raw)
                    }
                }
                else -> {
                    moovOut.write(mp4, child.start, child.size)
                }
            }
        }

        // Append Apple mebx still-image-time timed metadata track
        moovOut.write(
            buildStillImageTimeTrack(
                trackId = newMetaTrackId,
                movieTimescale = movieTimescale,
                movieDuration = movieDuration,
                stillTimeUs = stillTimeUs,
                sampleOffset = mebxSampleOffset,
                sampleSize = mebxSamplePayload.size,
            )
        )

        // Append Apple QuickTime movie-level meta (content.identifier = UUID)
        moovOut.write(buildQuickTimeContentIdMeta(uuid))

        out.write(makeBox("moov", moovOut.toByteArray()))
        return out.toByteArray()
    }

    private fun trackHandlerType(mp4: ByteArray, trak: Mp4Box): String? {
        val mdia = listBoxes(mp4, trak.dataStart, trak.end).firstOrNull { it.type == "mdia" } ?: return null
        val hdlr = listBoxes(mp4, mdia.dataStart, mdia.end).firstOrNull { it.type == "hdlr" } ?: return null
        if (hdlr.dataStart + 12 > hdlr.end) return null
        return String(mp4, hdlr.dataStart + 8, 4, Charsets.ISO_8859_1)
    }

    private fun trackIdOf(mp4: ByteArray, trak: Mp4Box): Int? {
        val tkhd = listBoxes(mp4, trak.dataStart, trak.end).firstOrNull { it.type == "tkhd" } ?: return null
        val ver = mp4[tkhd.dataStart].toInt() and 0xFF
        val idOff = if (ver == 1) tkhd.dataStart + 20 else tkhd.dataStart + 12
        if (idOff + 4 > tkhd.end) return null
        return ByteBuffer.wrap(mp4).order(ByteOrder.BIG_ENDIAN).getInt(idOff)
    }

    /**
     * Builds a native Apple QuickTime Sound Sample Description v2 (`lpcm`, `pcm_s16le`)
     * audio track with standard 4096-frame chunks — identical to iOS Live Photo `.MOV`s.
     */
    private fun buildQuickTimeLpcmTrack(
        trackId: Int,
        movieTimescale: Long,
        audio: DecodedPcmAudio,
        pcmDataOffset: Long,
    ): ByteArray {
        val bytesPerFrame = audio.channels * 2
        val totalFrames = audio.pcm16Le.size / bytesPerFrame
        val audioDurationMovie = maxOf(1L, (totalFrames.toLong() * movieTimescale) / audio.sampleRate.toLong())

        // tkhd (v0, 84 bytes body, volume = 0x0100 = 1.0)
        val tkhdBody = ByteArray(84)
        val tb = ByteBuffer.wrap(tkhdBody).order(ByteOrder.BIG_ENDIAN)
        tb.putInt(0, 0x0000000F) // enabled | in_movie | in_preview
        tb.putInt(12, trackId)
        tb.putInt(20, audioDurationMovie.toInt())
        tb.putShort(36, 0x0100.toShort()) // full audio volume (1.0)
        tb.putInt(40, 0x00010000)
        tb.putInt(56, 0x00010000)
        tb.putInt(72, 0x40000000)
        val tkhd = makeBox("tkhd", tkhdBody)

        // Optional edts/elst if audio begins after t=0
        val emptyTicks = ((audio.firstPtsUs * movieTimescale) / 1_000_000L).coerceAtLeast(0L)
        val edts = if (emptyTicks > 0L) {
            val elstBody = ByteArrayOutputStream(36).apply {
                write(intBytesBE(0))
                write(intBytesBE(2))
                write(intBytesBE(emptyTicks.toInt()))
                write(intBytesBE(-1))
                write(intBytesBE(0x00010000))
                write(intBytesBE(audioDurationMovie.toInt()))
                write(intBytesBE(0))
                write(intBytesBE(0x00010000))
            }.toByteArray()
            makeBox("edts", makeBox("elst", elstBody))
        } else {
            ByteArray(0)
        }

        // mdhd (v0, 24 bytes body)
        val mdhdBody = ByteArray(24)
        val mb = ByteBuffer.wrap(mdhdBody).order(ByteOrder.BIG_ENDIAN)
        mb.putInt(12, audio.sampleRate)
        mb.putInt(16, totalFrames)
        mb.putShort(20, 0x55C4.toShort()) // 'und'
        val mdhd = makeBox("mdhd", mdhdBody)

        // hdlr ('soun')
        val hdlrBody = ByteArrayOutputStream(48).apply {
            write(intBytesBE(0))
            write("mhlr".toByteArray(Charsets.US_ASCII))
            write("soun".toByteArray(Charsets.US_ASCII))
            write(ByteArray(12))
            write("Core Media Audio\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val hdlr = makeBox("hdlr", hdlrBody)

        // smhd + dinf
        val smhd = makeBox("smhd", ByteArray(8))
        val drefUrl = makeBox("url ", intBytesBE(1))
        val dinf = makeBox("dinf", makeBox("dref", intBytesBE(0) + intBytesBE(1) + drefUrl))

        // stsd -> QuickTime Sound Sample Description v2 ('lpcm', 72 bytes)
        val stsdEntry = ByteArray(72)
        val sb = ByteBuffer.wrap(stsdEntry).order(ByteOrder.BIG_ENDIAN)
        sb.putInt(0, 72)
        stsdEntry[4] = 'l'.code.toByte()
        stsdEntry[5] = 'p'.code.toByte()
        stsdEntry[6] = 'c'.code.toByte()
        stsdEntry[7] = 'm'.code.toByte()
        sb.putShort(14, 1)                                     // dataRefIndex = 1
        sb.putShort(16, 2)                                     // version = 2
        sb.putShort(24, 3)                                     // always3
        sb.putShort(26, 16)                                    // always16
        sb.putShort(28, (-2).toShort())                        // alwaysMinus2
        sb.putShort(30, 0)                                     // always0
        sb.putInt(32, 0x00010000)                              // always65536
        sb.putInt(36, 72)                                      // sizeOfStructOnly
        sb.putDouble(40, audio.sampleRate.toDouble())          // audioSampleRate
        sb.putInt(48, audio.channels)                          // numAudioChannels
        sb.putInt(52, 0x7F000000)                              // always7F000000
        sb.putInt(56, 16)                                      // constBitsPerChannel
        sb.putInt(60, 0x0000000C)                              // SignedInteger | Packed, LittleEndian
        sb.putInt(64, bytesPerFrame)                           // constBytesPerAudioPacket
        sb.putInt(68, 1)                                       // constLPCMFramesPerAudioPacket
        val stsd = makeBox("stsd", intBytesBE(0) + intBytesBE(1) + stsdEntry)

        // Split PCM into 4096-frame chunks (~93 ms each, matching Apple AVAssetWriter)
        val chunkFrames = 4096
        val fullChunks = totalFrames / chunkFrames
        val remFrames = totalFrames % chunkFrames
        val totalChunks = fullChunks + if (remFrames > 0) 1 else 0

        val stts = makeBox("stts", intBytesBE(0) + intBytesBE(1) + intBytesBE(totalFrames) + intBytesBE(1))
        val stscBody = ByteArrayOutputStream(32).apply {
            write(intBytesBE(0))
            if (fullChunks > 0 && remFrames > 0) {
                write(intBytesBE(2))
                write(intBytesBE(1)); write(intBytesBE(chunkFrames)); write(intBytesBE(1))
                write(intBytesBE(fullChunks + 1)); write(intBytesBE(remFrames)); write(intBytesBE(1))
            } else if (fullChunks > 0) {
                write(intBytesBE(1))
                write(intBytesBE(1)); write(intBytesBE(chunkFrames)); write(intBytesBE(1))
            } else {
                write(intBytesBE(1))
                write(intBytesBE(1)); write(intBytesBE(remFrames)); write(intBytesBE(1))
            }
        }.toByteArray()
        val stsc = makeBox("stsc", stscBody)
        val stsz = makeBox("stsz", intBytesBE(0) + intBytesBE(bytesPerFrame) + intBytesBE(totalFrames))

        val lastOffset = pcmDataOffset + (totalChunks.toLong() - 1L).coerceAtLeast(0L) * chunkFrames.toLong() * bytesPerFrame.toLong()
        val chunkBox = if (lastOffset <= 0xFFFFFFFFL) {
            val stcoBody = ByteArrayOutputStream(8 + totalChunks * 4).apply {
                write(intBytesBE(0))
                write(intBytesBE(totalChunks))
                for (c in 0 until totalChunks) {
                    val off = pcmDataOffset + c.toLong() * chunkFrames.toLong() * bytesPerFrame.toLong()
                    write(intBytesBE(off.toInt()))
                }
            }.toByteArray()
            makeBox("stco", stcoBody)
        } else {
            val co64Body = ByteBuffer.allocate(8 + totalChunks * 8).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(0)
                putInt(totalChunks)
                for (c in 0 until totalChunks) {
                    val off = pcmDataOffset + c.toLong() * chunkFrames.toLong() * bytesPerFrame.toLong()
                    putLong(off)
                }
            }.array()
            makeBox("co64", co64Body)
        }

        val stbl = makeBox("stbl", stsd + stts + stsc + stsz + chunkBox)
        val minf = makeBox("minf", smhd + dinf + stbl)
        val mdia = makeBox("mdia", mdhd + hdlr + minf)
        return makeBox("trak", tkhd + edts + mdia)
    }

    /**
     * Builds the Apple QuickTime `moov/meta` box carrying
     * `com.apple.quicktime.content.identifier` = [uuid].
     * Note: In Apple QuickTime (`qt  `), `meta` is a plain container (no version/flags).
     */
    private fun buildQuickTimeContentIdMeta(uuid: String): ByteArray {
        val hdlrBody = ByteArrayOutputStream(32).apply {
            write(intBytesBE(0)) // version + flags
            write(intBytesBE(0)) // pre_defined
            write("mdta".toByteArray(Charsets.US_ASCII))
            write(ByteArray(12)) // reserved
            write(0)             // empty name
        }.toByteArray()
        val hdlr = makeBox("hdlr", hdlrBody)

        val keyBytes = "com.apple.quicktime.content.identifier".toByteArray(Charsets.US_ASCII)
        val keyEntry = makeBox("mdta", keyBytes)
        val keysBody = ByteArrayOutputStream(8 + keyEntry.size).apply {
            write(intBytesBE(0)) // version + flags
            write(intBytesBE(1)) // entry_count = 1
            write(keyEntry)
        }.toByteArray()
        val keys = makeBox("keys", keysBody)

        val uuidBytes = uuid.toByteArray(Charsets.UTF_8)
        val dataBody = ByteArrayOutputStream(8 + uuidBytes.size).apply {
            write(intBytesBE(1)) // type = 1 (UTF-8)
            write(intBytesBE(0)) // locale = 0
            write(uuidBytes)
        }.toByteArray()
        val dataBox = makeBox("data", dataBody)
        val ilstItem = makeBox(intBytesBE(1), dataBox)
        val ilst = makeBox("ilst", ilstItem)

        return makeBox("meta", hdlr + keys + ilst)
    }

    /**
     * Builds the QuickTime `mebx` timed metadata `trak` declaring
     * `com.apple.quicktime.still-image-time` (SInt8 type 65) positioned at [stillTimeUs].
     */
    private fun buildStillImageTimeTrack(
        trackId: Int,
        movieTimescale: Long,
        movieDuration: Long,
        stillTimeUs: Long,
        sampleOffset: Long,
        sampleSize: Int,
    ): ByteArray {
        val mdTimescale = 600
        val sampleDurMd = 30 // 50 ms at 600 Hz

        // tkhd (v0, 84 bytes body)
        val tkhdBody = ByteArray(84)
        val tb = ByteBuffer.wrap(tkhdBody).order(ByteOrder.BIG_ENDIAN)
        tb.putInt(0, 0x0000000F) // version=0, flags=enabled|in_movie|in_preview
        tb.putInt(12, trackId)
        tb.putInt(20, movieDuration.coerceAtLeast(1L).toInt())
        // Identity unity matrix at offset 40
        tb.putInt(40, 0x00010000)
        tb.putInt(56, 0x00010000)
        tb.putInt(72, 0x40000000)
        val tkhd = makeBox("tkhd", tkhdBody)

        // edts/elst positioning the single still-image-time sample at stillTimeUs
        val stillMovieTicks = ((stillTimeUs.coerceAtLeast(0L) * movieTimescale) / 1_000_000L)
            .coerceIn(0L, movieDuration.coerceAtLeast(1L))
        val sampleMovieTicks = maxOf(1L, (movieTimescale * sampleDurMd.toLong()) / mdTimescale.toLong())
        val elstBody = ByteArrayOutputStream(36).apply {
            write(intBytesBE(0)) // version=0, flags=0
            if (stillMovieTicks > 0L) {
                write(intBytesBE(2))
                // Empty edit up to stillTimeUs
                write(intBytesBE(stillMovieTicks.toInt()))
                write(intBytesBE(-1))
                write(intBytesBE(0x00010000))
                // Active edit pointing at sample 0
                write(intBytesBE(sampleMovieTicks.toInt()))
                write(intBytesBE(0))
                write(intBytesBE(0x00010000))
            } else {
                write(intBytesBE(1))
                write(intBytesBE(sampleMovieTicks.toInt()))
                write(intBytesBE(0))
                write(intBytesBE(0x00010000))
            }
        }.toByteArray()
        val edts = makeBox("edts", makeBox("elst", elstBody))

        // mdhd (v0, 24 bytes body)
        val mdhdBody = ByteArray(24)
        val mb = ByteBuffer.wrap(mdhdBody).order(ByteOrder.BIG_ENDIAN)
        mb.putInt(12, mdTimescale)
        mb.putInt(16, sampleDurMd)
        mb.putShort(20, 0x55C4.toShort()) // language = 'und'
        val mdhd = makeBox("mdhd", mdhdBody)

        // hdlr ('meta')
        val hdlrBody = ByteArrayOutputStream(48).apply {
            write(intBytesBE(0))
            write("mhlr".toByteArray(Charsets.US_ASCII))
            write("meta".toByteArray(Charsets.US_ASCII))
            write(ByteArray(12))
            write("Core Media Metadata\u0000".toByteArray(Charsets.US_ASCII))
        }.toByteArray()
        val hdlr = makeBox("hdlr", hdlrBody)

        // nmhd + dinf
        val nmhd = makeBox("nmhd", intBytesBE(0))
        val drefUrl = makeBox("url ", intBytesBE(1))
        val dinf = makeBox("dinf", makeBox("dref", intBytesBE(0) + intBytesBE(1) + drefUrl))

        // stsd -> mebx -> keys -> local_key(1) -> keyd + dtyp(0, 65)
        val keyd = makeBox("keyd", "mdtacom.apple.quicktime.still-image-time".toByteArray(Charsets.US_ASCII))
        val dtyp = makeBox("dtyp", intBytesBE(0) + intBytesBE(65))
        val localKey = makeBox(intBytesBE(1), keyd + dtyp)
        val mebxKeys = makeBox("keys", localKey)
        val mebxBody = ByteArray(8).apply {
            this[6] = 0
            this[7] = 1 // data_reference_index = 1
        } + mebxKeys
        val mebx = makeBox("mebx", mebxBody)
        val stsd = makeBox("stsd", intBytesBE(0) + intBytesBE(1) + mebx)

        val stts = makeBox("stts", intBytesBE(0) + intBytesBE(1) + intBytesBE(1) + intBytesBE(sampleDurMd))
        val stsc = makeBox("stsc", intBytesBE(0) + intBytesBE(1) + intBytesBE(1) + intBytesBE(1) + intBytesBE(1))
        val stsz = makeBox("stsz", intBytesBE(0) + intBytesBE(sampleSize) + intBytesBE(1))
        val chunkBox = if (sampleOffset <= 0xFFFFFFFFL) {
            makeBox("stco", intBytesBE(0) + intBytesBE(1) + intBytesBE(sampleOffset.toInt()))
        } else {
            val co64 = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                .putInt(0).putInt(1).putLong(sampleOffset).array()
            makeBox("co64", co64)
        }

        val stbl = makeBox("stbl", stsd + stts + stsc + stsz + chunkBox)
        val minf = makeBox("minf", nmhd + dinf + stbl)
        val mdia = makeBox("mdia", mdhd + hdlr + minf)
        return makeBox("trak", tkhd + edts + mdia)
    }

    private fun shiftTrackChunkOffsetsInPlace(buf: ByteArray, start: Int, end: Int, delta: Long) {
        val containers = setOf("trak", "mdia", "minf", "stbl")
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN)
        for (box in listBoxes(buf, start, end)) {
            when (box.type) {
                in containers -> shiftTrackChunkOffsetsInPlace(buf, box.dataStart, box.end, delta)
                "stco" -> {
                    if (box.dataStart + 8 <= box.end) {
                        val count = bb.getInt(box.dataStart + 4)
                        for (i in 0 until count) {
                            val offPos = box.dataStart + 8 + i * 4
                            if (offPos + 4 > box.end) break
                            val cur = bb.getInt(offPos).toLong() and 0xFFFFFFFFL
                            bb.putInt(offPos, (cur + delta).toInt())
                        }
                    }
                }
                "co64" -> {
                    if (box.dataStart + 8 <= box.end) {
                        val count = bb.getInt(box.dataStart + 4)
                        for (i in 0 until count) {
                            val offPos = box.dataStart + 8 + i * 8
                            if (offPos + 8 > box.end) break
                            val cur = bb.getLong(offPos)
                            bb.putLong(offPos, cur + delta)
                        }
                    }
                }
            }
        }
    }

    private fun listBoxes(buf: ByteArray, start: Int, end: Int): List<Mp4Box> {
        val out = mutableListOf<Mp4Box>()
        val bb = ByteBuffer.wrap(buf).order(ByteOrder.BIG_ENDIAN)
        var pos = start
        while (pos + 8 <= end) {
            val size32 = bb.getInt(pos).toLong() and 0xFFFFFFFFL
            val type = String(buf, pos + 4, 4, Charsets.ISO_8859_1)
            val headerSize: Int
            val boxSize: Long
            when (size32) {
                0L -> {
                    headerSize = 8
                    boxSize = (end - pos).toLong()
                }
                1L -> {
                    if (pos + 16 > end) break
                    headerSize = 16
                    boxSize = bb.getLong(pos + 8)
                }
                else -> {
                    headerSize = 8
                    boxSize = size32
                }
            }
            if (boxSize < headerSize || pos + boxSize > end) break
            out += Mp4Box(type, pos, headerSize, boxSize.toInt())
            pos += boxSize.toInt()
        }
        return out
    }

    private fun makeBox(type: String, body: ByteArray): ByteArray =
        makeBox(type.toByteArray(Charsets.ISO_8859_1), body)

    private fun makeBox(typeBytes: ByteArray, body: ByteArray): ByteArray {
        val out = ByteArray(8 + body.size)
        val bb = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(out.size)
        bb.put(typeBytes, 0, 4)
        bb.put(body)
        return out
    }

    private fun intBytesBE(v: Int): ByteArray =
        ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(v).array()

    // ── Small utilities ────────────────────────────────────────────────────────

    private fun isJpegName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        return ext == "jpg" || ext == "jpeg"
    }

    private fun toAppleStem(fileName: String): String {
        val stem = fileName.substringBeforeLast('.')
        return when {
            stem.startsWith("MVIMG_", ignoreCase = true) -> "IMG_" + stem.substring(6)
            stem.startsWith("IMG_", ignoreCase = true) -> stem
            else -> "IMG_${stem.ifBlank { "LivePhoto" }}"
        }
    }

    private fun startsWith(buf: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset < 0 || offset + prefix.size > buf.size) return false
        for (i in prefix.indices) {
            if (buf[offset + i] != prefix[i]) return false
        }
        return true
    }

    private fun readFully(fis: FileInputStream, dst: ByteArray) {
        var off = 0
        while (off < dst.size) {
            val n = fis.read(dst, off, dst.size - off)
            if (n <= 0) throw IllegalStateException("Unexpected EOF")
            off += n
        }
    }

    private fun skipFully(fis: FileInputStream, count: Long) {
        var remaining = count
        while (remaining > 0L) {
            val skipped = fis.skip(remaining)
            if (skipped <= 0L) {
                if (fis.read() < 0) throw IllegalStateException("Unexpected EOF during skip")
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }

    private fun log(file: File?, level: String, msg: String) {
        if (level == "W") Log.w(TAG, msg) else Log.i(TAG, msg)
        val f = file ?: return
        runCatching {
            if (f.exists() && f.length() > 64 * 1024) {
                val tail = f.readBytes().let { b -> b.copyOfRange(maxOf(0, b.size - 16 * 1024), b.size) }
                f.writeBytes(tail)
            }
            val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            FileOutputStream(f, true).use { it.write("$ts $level [TX] $msg\n".toByteArray(Charsets.UTF_8)) }
        }
    }
}
