package com.th0rgal.razrairdrop

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.AudioFormat
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Process
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Converts received iPhone Live Photo pairs (.HEIC/.JPG + .MOV, or .pvt bundles)
 * into single Xiaomi HyperOS / Android Motion Photo JPEGs (`MVIMG_*.jpg`).
 *
 * All media decoding, EXIF copying, MP4 remuxing, and XMP muxing run strictly
 * inside the unprivileged app sandbox on staged copies; root is used only to
 * copy candidate files out of and place the final MVIMG file into the user's
 * AirDrop download folder.
 */
object MotionPhotoConverter {
    private const val TAG = "MotionPhotoConv"
    private const val PREFS_NAME = "airdrop_prefs"
    private const val KEY_ENABLED = "convert_live_photos"
    private const val MAX_LIVE_VIDEO_US = 12_000_000L
    private const val MAX_CROSS_TRANSFER_AGE_MS = 30_000L
    @Volatile private var logFile: File? = null

    private fun logInfo(msg: String) {
        Log.i(TAG, msg)
        appendDiagLog("I", msg)
    }

    private fun logWarn(msg: String, t: Throwable? = null) {
        if (t != null) Log.w(TAG, msg, t) else Log.w(TAG, msg)
        val extra = if (t != null) ": ${t.javaClass.simpleName}: ${t.message}" else ""
        appendDiagLog("W", "$msg$extra")
    }

    private fun appendDiagLog(level: String, msg: String) {
        val f = logFile ?: return
        runCatching {
            if (f.exists() && f.length() > 64 * 1024) {
                val tail = f.readBytes().let { b -> b.copyOfRange(maxOf(0, b.size - 16 * 1024), b.size) }
                f.writeBytes(tail)
            }
            val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            FileOutputStream(f, true).use { it.write("$ts $level $msg\n".toByteArray(Charsets.UTF_8)) }
        }
    }

    private val IMAGE_EXTS = setOf("heic", "heif", "jpg", "jpeg")
    private val VIDEO_EXTS = setOf("mov", "mp4")
    private val BUNDLE_EXTS = setOf("pvt", "photosasset")
    private val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
    private val EXIF_HEADER = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
    private val UUID_RE = Regex(
        "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
    )

    private val COPY_EXIF_TAGS = listOf(
        "DateTime",
        "DateTimeOriginal",
        "DateTimeDigitized",
        "SubSecTime",
        "SubSecTimeOriginal",
        "SubSecTimeDigitized",
        "OffsetTime",
        "OffsetTimeOriginal",
        "OffsetTimeDigitized",
        "Make",
        "Model",
        "LensMake",
        "LensModel",
        "FNumber",
        "ApertureValue",
        "ExposureTime",
        "ISOSpeedRatings",
        "PhotographicSensitivity",
        "FocalLength",
        "FocalLengthIn35mmFilm",
        "Flash",
        "WhiteBalance",
        "ExposureBiasValue",
        "MeteringMode",
        "SceneCaptureType",
        "GPSLatitude",
        "GPSLatitudeRef",
        "GPSLongitude",
        "GPSLongitudeRef",
        "GPSAltitude",
        "GPSAltitudeRef",
        "GPSTimeStamp",
        "GPSDateStamp",
        "ImageDescription",
        "UserComment",
    )

    data class ConvertedFile(
        val name: String,
        val path: String,
        val size: Long,
    )

    data class Result(
        val finalPaths: List<String>,
        val convertedFiles: List<ConvertedFile>,
        val consumedPartnerId: String? = null,
    )

    private data class StagedItem(
        val origPath: String,
        val stagedFile: File,
        val isImage: Boolean,
        val pvtDir: String? = null,
    )

    private data class VideoInfo(
        val durationUs: Long,
        val rotation: Int,
        val hasVideo: Boolean,
    )

    private data class LivePair(
        val image: StagedItem,
        val video: StagedItem,
        val cleanupDir: String?,
        val rotation: Int,
        val durationUs: Long,
        val outputStem: String,
    )

    fun isEnabled(ctx: Context): Boolean =
        ctx.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, true)

    fun setEnabled(ctx: Context, enabled: Boolean) {
        ctx.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }

    /** Quickly checks whether paths might contain a Live Photo without hitting disk or root. */
    fun mightContainLivePhoto(ctx: Context, paths: List<String>, currentEntryId: String): Boolean {
        if (!isEnabled(ctx) || paths.isEmpty()) return false
        if (paths.any { isBundlePath(it.trimEnd('/')) }) return true
        val hasImg = paths.any { isImagePath(it) }
        val hasVid = paths.any { isVideoPath(it) }
        if (hasImg && hasVid) return true
        if (paths.size == 1 && (hasImg || hasVid)) {
            return findRecentPartner(ctx, paths.first(), currentEntryId) != null
        }
        return false
    }

    fun convertReceived(
        ctx: Context,
        rawPaths: List<String>,
        currentEntryId: String,
    ): Result? {
        logFile = File(ctx.applicationContext.filesDir, "motion_photo.log")
        if (!isEnabled(ctx) || rawPaths.isEmpty()) return null
        val sanitized = rawPaths.mapNotNull(::sanitizeStoragePath).distinct()
        if (sanitized.isEmpty()) return null

        var partnerEntryId: String? = null
        val expandedInputs = if (
            sanitized.size == 1 &&
            !isBundlePath(sanitized[0]) &&
            (isImagePath(sanitized[0]) || isVideoPath(sanitized[0])) &&
            !(sanitized.any(::isImagePath) && sanitized.any(::isVideoPath))
        ) {
            val partner = findRecentPartner(ctx, sanitized[0], currentEntryId)
            if (partner != null) {
                partnerEntryId = partner.first
                sanitized + partner.second
            } else {
                sanitized
            }
        } else {
            sanitized
        }

        val hasBundle = expandedInputs.any(::isBundlePath)
        val hasImg = expandedInputs.any(::isImagePath)
        val hasVid = expandedInputs.any(::isVideoPath)
        if (!hasBundle && !(hasImg && hasVid)) return null

        val stageDir = File(ctx.cacheDir, "mp_${System.nanoTime()}")
        stageDir.mkdirs()
        try {
            val staged = stageInputsViaSu(expandedInputs, stageDir)
            if (staged.isEmpty()) return null

            val pairs = matchPairs(staged)
            if (pairs.isEmpty()) return null

            val consumedOriginals = mutableSetOf<String>()
            val producedPaths = mutableListOf<String>()
            val convertedHistoryFiles = mutableListOf<ConvertedFile>()

            for ((idx, pair) in pairs.withIndex()) {
                val rawParent = File(pair.cleanupDir ?: pair.image.origPath).parent ?: continue
                val destDir = if (rawParent == "/sdcard/Download/AirDrop" ||
                    rawParent == "/storage/emulated/0/Download/AirDrop"
                ) {
                    "/sdcard/DCIM/AirDrop"
                } else {
                    rawParent
                }
                val mp4Tmp = File(stageDir, "clip_$idx.mp4")
                val stillTmp = File(stageDir, "still_$idx.jpg")
                val outTmp = File(stageDir, "out_$idx.jpg")

                val remuxOk = remuxToMp4(pair.video.stagedFile, mp4Tmp, pair.rotation)
                if (!remuxOk || !mp4Tmp.exists() || mp4Tmp.length() <= 0L) {
                    Log.w(TAG, "Failed to remux ${pair.video.origPath}")
                    continue
                }

                val jpegSource = if (extOf(pair.image.origPath) in setOf("heic", "heif")) {
                    if (!convertHeicToJpeg(pair.image.stagedFile, stillTmp)) {
                        Log.w(TAG, "Failed to decode HEIC ${pair.image.origPath}")
                        continue
                    }
                    stillTmp
                } else {
                    pair.image.stagedFile
                }

                val ptsUs = if (pair.durationUs > 0L) pair.durationUs / 2L else -1L
                if (!muxMotionPhotoJpeg(jpegSource, mp4Tmp, outTmp, ptsUs)) {
                    Log.w(TAG, "Failed to mux Motion Photo XMP/MP4 for ${pair.image.origPath}")
                    continue
                }

                val desiredName = buildMvimgFileName(pair.outputStem)
                val cleanupPaths = if (pair.cleanupDir != null) {
                    listOf(pair.cleanupDir)
                } else {
                    listOf(pair.image.origPath, pair.video.origPath)
                }

                val finalPath = installConvertedOutputViaSu(
                    stagedOut = outTmp,
                    destDir = destDir,
                    desiredName = desiredName,
                    deleteOriginals = cleanupPaths,
                )
                if (finalPath != null) {
                    consumedOriginals += pair.image.origPath
                    consumedOriginals += pair.video.origPath
                    pair.cleanupDir?.let { consumedOriginals += it }
                    producedPaths += finalPath
                    convertedHistoryFiles += ConvertedFile(File(finalPath).name, finalPath, outTmp.length())
                    updateReceivedTsv(cleanupPaths, finalPath, outTmp.length())
                    logInfo("Converted Live Photo -> $finalPath (${outTmp.length()} B)")
                }
            }

            if (convertedHistoryFiles.isEmpty()) return null

            val remaining = sanitized.filterNot { it in consumedOriginals }
            val remainingFiles = remaining.map { p ->
                ConvertedFile(File(p).name, p, 0L)
            }
            return Result(
                finalPaths = producedPaths + remaining,
                convertedFiles = convertedHistoryFiles + remainingFiles,
                consumedPartnerId = if (partnerEntryId != null &&
                    expandedInputs.last() in consumedOriginals
                ) partnerEntryId else null,
            )
        } catch (t: Throwable) {
            Log.w(TAG, "Motion Photo conversion error", t)
            return null
        } finally {
            stageDir.deleteRecursively()
        }
    }

    private fun updateReceivedTsv(replacedPaths: List<String>, newPath: String, newSize: Long) {
        val tsv = File("/data/local/tmp/awdl/received.tsv")
        if (!tsv.exists()) return
        runCatching {
            val replaced = replacedPaths.map { it.trimEnd('/') }.toSet()
            val lines = tsv.readLines()
            var wroteReplacement = false
            val updated = buildList {
                for (line in lines) {
                    val parts = line.split('\t')
                    if (parts.size >= 4 && parts[2].trimEnd('/') in replaced) {
                        if (!wroteReplacement) {
                            add("${parts[0]}\t${parts[1]}\t$newPath\t$newSize")
                            wroteReplacement = true
                        }
                    } else {
                        add(line)
                    }
                }
            }
            tsv.writeText(updated.joinToString("\n") + if (updated.isNotEmpty()) "\n" else "")
        }
    }

    private fun findRecentPartner(
        @Suppress("UNUSED_PARAMETER") ctx: Context,
        currentPath: String,
        @Suppress("UNUSED_PARAMETER") currentEntryId: String,
    ): Pair<String, String>? {
        val tsv = File("/data/local/tmp/awdl/received.tsv")
        if (!tsv.exists()) return null
        val wantVideo = isImagePath(currentPath)
        val currentStem = normalizedStem(currentPath)
        val nowSec = System.currentTimeMillis() / 1000L
        val maxAgeSec = MAX_CROSS_TRANSFER_AGE_MS / 1000L
        val lines = runCatching { tsv.readLines() }.getOrNull() ?: return null
        for (line in lines.asReversed()) {
            val parts = line.split('\t')
            if (parts.size < 3) continue
            val ts = parts[0].toLongOrNull() ?: continue
            if (nowSec - ts > maxAgeSec) break
            val candidate = sanitizeStoragePath(parts[2]) ?: continue
            if (candidate == currentPath) continue
            val rightType = if (wantVideo) isVideoPath(candidate) else isImagePath(candidate)
            if (rightType && normalizedStem(candidate) == currentStem) {
                return candidate to candidate
            }
        }
        return null
    }

    private fun stageInputsViaSu(paths: List<String>, stageDir: File): List<StagedItem> {
        val uid = Process.myUid()
        val sb = StringBuilder()
        sb.append("STAGE=").append(shellQuote(stageDir.absolutePath)).append('\n')
        sb.append("UID=").append(uid).append('\n')
        sb.append("pidx=0\n")
        for (p in paths) {
            val qp = shellQuote(p)
            sb.append("p=").append(qp).append('\n')
            sb.append("pidx=\$((pidx + 1))\n")
            sb.append(
                """
                if [ -d "${'$'}p" ]; then
                  idx=0
                  find "${'$'}p" -maxdepth 3 -type f 2>/dev/null | while IFS= read -r f; do
                    [ -f "${'$'}f" ] || continue
                    bn=${'$'}(basename "${'$'}f")
                    case "${'$'}bn" in ._*|.*) continue ;; esac
                    ext=$(printf '%s' "${'$'}{bn##*.}" | tr 'A-Z' 'a-z')
                    case "${'$'}ext" in
                      heic|heif|jpg|jpeg|mov|mp4)
                        dst="${'$'}STAGE/item_${'$'}{pidx}_${'$'}{idx}.${'$'}ext"
                        if cp -f "${'$'}f" "${'$'}dst" 2>/dev/null; then
                          chown "${'$'}UID:${'$'}UID" "${'$'}dst" 2>/dev/null || true
                          chmod 0644 "${'$'}dst" 2>/dev/null || true
                          printf 'PVT\t%s\t%s\t%s\n' "${'$'}p" "${'$'}f" "${'$'}dst"
                          idx=$((idx + 1))
                        fi
                        ;;
                    esac
                  done
                elif [ -f "${'$'}p" ]; then
                  bn=${'$'}(basename "${'$'}p")
                  ext=$(printf '%s' "${'$'}{bn##*.}" | tr 'A-Z' 'a-z')
                  dst="${'$'}STAGE/item_${'$'}{pidx}.${'$'}ext"
                  if cp -f "${'$'}p" "${'$'}dst" 2>/dev/null; then
                    chown "${'$'}UID:${'$'}UID" "${'$'}dst" 2>/dev/null || true
                    chmod 0644 "${'$'}dst" 2>/dev/null || true
                    printf 'FILE\t%s\t%s\t%s\n' "" "${'$'}p" "${'$'}dst"
                  fi
                fi
                """.trimIndent()
            ).append('\n')
        }

        val out = runSuScript(sb.toString(), timeoutSec = 20) ?: return emptyList()
        val items = mutableListOf<StagedItem>()
        for (line in out.lineSequence()) {
            val parts = line.split('\t')
            if (parts.size < 4) continue
            val pvt = parts[1].ifBlank { null }
            val orig = parts[2]
            val stagedFile = File(parts[3])
            if (!stagedFile.isFile) continue
            val img = isImagePath(orig)
            val vid = isVideoPath(orig)
            if (img || vid) {
                items += StagedItem(origPath = orig, stagedFile = stagedFile, isImage = img, pvtDir = pvt)
            }
        }
        return items
    }

    private fun matchPairs(items: List<StagedItem>): List<LivePair> {
        val pairs = mutableListOf<LivePair>()
        val used = mutableSetOf<String>()

        // 1. Pair entries from the same .pvt / .photosasset directory first
        val byPvt = items.filter { it.pvtDir != null }.groupBy { it.pvtDir!! }
        for ((pvtDir, group) in byPvt) {
            val img = group.filter { it.isImage }.maxByOrNull { it.stagedFile.length() } ?: continue
            val vidPair = group.filter { !it.isImage }
                .sortedByDescending { it.stagedFile.length() }
                .firstNotNullOfOrNull { v ->
                    val info = inspectVideo(v.stagedFile)
                    if (info.hasVideo) v to info else null
                } ?: continue
            val (vid, vInfo) = vidPair
            used += img.origPath
            used += vid.origPath
            pairs += LivePair(
                image = img,
                video = vid,
                cleanupDir = pvtDir,
                rotation = vInfo.rotation,
                durationUs = vInfo.durationUs,
                outputStem = baseStem(pvtDir).ifBlank { baseStem(img.origPath) },
            )
        }

        // 2. Pair loose image + video files received together
        val images = items.filter { it.isImage && it.origPath !in used }
        val videos = items.filter { !it.isImage && it.origPath !in used }
        if (images.isEmpty() || videos.isEmpty()) return pairs

        val videoMeta = videos.associateWith { inspectVideo(it.stagedFile) }
        val videoUuids = videos.associateWith { extractUuids(it.stagedFile) }
        val imageUuids = images.associateWith { extractUuids(it.stagedFile) }

        for (img in images) {
            if (img.origPath in used) continue
            val iUuids = imageUuids[img].orEmpty()
            val iStem = normalizedStem(img.origPath)

            // Prefer exact UUID match
            var matchedVid: StagedItem? = if (iUuids.isNotEmpty()) {
                videos.firstOrNull { v ->
                    v.origPath !in used &&
                        (videoMeta[v]?.hasVideo == true) &&
                        (videoMeta[v]?.durationUs ?: 0L) <= MAX_LIVE_VIDEO_US &&
                        iUuids.any { it in videoUuids[v].orEmpty() }
                }
            } else {
                null
            }

            // Fallback: same normalized filename stem with short duration, as long as UUIDs don't conflict
            if (matchedVid == null) {
                matchedVid = videos.firstOrNull { v ->
                    val meta = videoMeta[v] ?: return@firstOrNull false
                    if (v.origPath in used || !meta.hasVideo) return@firstOrNull false
                    if (meta.durationUs <= 0L || meta.durationUs > MAX_LIVE_VIDEO_US) return@firstOrNull false
                    if (normalizedStem(v.origPath) != iStem) return@firstOrNull false
                    val vUuids = videoUuids[v].orEmpty()
                    iUuids.isEmpty() || vUuids.isEmpty() || iUuids.any { it in vUuids }
                }
            }

            if (matchedVid != null) {
                val meta = videoMeta[matchedVid]!!
                used += img.origPath
                used += matchedVid.origPath
                pairs += LivePair(
                    image = img,
                    video = matchedVid,
                    cleanupDir = null,
                    rotation = meta.rotation,
                    durationUs = meta.durationUs,
                    outputStem = baseStem(img.origPath),
                )
            }
        }
        return pairs
    }

    private fun inspectVideo(file: File): VideoInfo {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var durationUs = 0L
            var rotation = 0
            var hasVideo = false
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    hasVideo = true
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        durationUs = fmt.getLong(MediaFormat.KEY_DURATION)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotation = fmt.getInteger(MediaFormat.KEY_ROTATION)
                    }
                    break
                }
            }
            VideoInfo(durationUs = durationUs, rotation = rotation, hasVideo = hasVideo)
        } catch (t: Throwable) {
            Log.w(TAG, "inspectVideo failed for ${file.name}", t)
            VideoInfo(0L, 0, false)
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun extractUuids(file: File): Set<String> {
        val out = mutableSetOf<String>()
        val len = file.length()
        val chunkSize = (256 * 1024).toLong()
        fun scanWindow(offset: Long, maxBytes: Int) {
            if (offset >= len || maxBytes <= 0) return
            val buf = ByteArray(minOf(maxBytes.toLong(), len - offset).toInt())
            FileInputStream(file).use { fis ->
                if (offset > 0) fis.skip(offset)
                var readTotal = 0
                while (readTotal < buf.size) {
                    val n = fis.read(buf, readTotal, buf.size - readTotal)
                    if (n <= 0) break
                    readTotal += n
                }
            }
            val text = String(buf, Charsets.ISO_8859_1)
            UUID_RE.findAll(text).forEach { m ->
                out += m.value.uppercase(Locale.US)
            }
        }
        runCatching {
            scanWindow(0L, chunkSize.toInt())
            if (len > chunkSize) {
                scanWindow(maxOf(chunkSize, len - chunkSize), chunkSize.toInt())
            }
        }
        return out
    }

    private data class EncodedSample(
        val data: ByteArray,
        val ptsUs: Long,
        val flags: Int,
    )

    private data class EncodedAudioTrack(
        val format: MediaFormat,
        val samples: List<EncodedSample>,
    )

    private fun remuxToMp4(srcMov: File, dstMp4: File, rotation: Int): Boolean {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(srcMov.absolutePath)
            val trackMap = mutableMapOf<Int, Int>()
            var maxBufSize = 1024 * 1024
            var transcodedAudio: EncodedAudioTrack? = null
            var transcodedAudioDst = -1
            var hasAudio = false

            muxer = MediaMuxer(dstMp4.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) muxer.setOrientationHint(rotation)

            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                logInfo("Track $i in ${srcMov.name}: mime=$mime")
                if (mime.startsWith("video/")) {
                    val dstIdx = runCatching { muxer.addTrack(fmt) }.getOrNull() ?: continue
                    trackMap[i] = dstIdx
                    extractor.selectTrack(i)
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxBufSize = maxOf(maxBufSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                } else if (mime.startsWith("audio/") && !hasAudio) {
                    val directIdx = runCatching { muxer.addTrack(fmt) }.getOrNull()
                    if (directIdx != null) {
                        trackMap[i] = directIdx
                        extractor.selectTrack(i)
                        hasAudio = true
                        if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            maxBufSize = maxOf(maxBufSize, fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                        }
                        logInfo("Audio track $i passthrough ($mime)")
                    } else {
                        logInfo("Audio track $i ($mime) unsupported by MP4 muxer; transcoding to AAC")
                        val encoded = encodeAudioTrackToAac(srcMov, i, fmt)
                        if (encoded != null && encoded.samples.isNotEmpty()) {
                            val aacIdx = runCatching { muxer.addTrack(encoded.format) }.getOrNull()
                            if (aacIdx != null) {
                                transcodedAudio = encoded
                                transcodedAudioDst = aacIdx
                                hasAudio = true
                                logInfo("Transcoded audio track $i -> AAC (${encoded.samples.size} frames)")
                            }
                        } else {
                            logWarn("Audio track $i transcoding failed; trying QT fallback")
                        }
                    }
                }
            }
            if (trackMap.isEmpty()) return false

            // Android's MediaExtractor frequently hides QuickTime v2 LPCM (`lpcm`) audio tracks
            // in iPhone Live Photo .MOV files. Parse the QuickTime `soun` track directly and
            // encode its PCM samples to AAC so Xiaomi Gallery plays Live Photo sound.
            if (!hasAudio) {
                val qtAudio = extractQuickTimePcmToAac(srcMov)
                if (qtAudio != null && qtAudio.samples.isNotEmpty()) {
                    val aacIdx = runCatching { muxer.addTrack(qtAudio.format) }.getOrNull()
                    if (aacIdx != null) {
                        transcodedAudio = qtAudio
                        transcodedAudioDst = aacIdx
                        hasAudio = true
                        logInfo("Fallback QT audio -> AAC (${qtAudio.samples.size} frames)")
                    } else {
                        logWarn("MediaMuxer rejected transcoded QT AAC format")
                    }
                }
            }

            // Find smallest initial sample PTS across both extractor and transcoded audio
            // in case QuickTime edit lists yield negative timestamps.
            var minPts = Long.MAX_VALUE
            var seen = 0
            while (seen < 16) {
                val idx = extractor.sampleTrackIndex
                if (idx < 0) break
                if (idx in trackMap) {
                    minPts = minOf(minPts, extractor.sampleTime)
                    seen++
                }
                extractor.advance()
            }
            transcodedAudio?.samples?.firstOrNull()?.let { firstA ->
                minPts = minOf(minPts, firstA.ptsUs)
            }
            val ptsShift = if (minPts != Long.MAX_VALUE && minPts < 0L) -minPts else 0L
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            muxer.start()
            val buffer = ByteBuffer.allocate(maxBufSize)
            val info = MediaCodec.BufferInfo()
            var lastAudioPts = Long.MIN_VALUE
            val aSamples = transcodedAudio?.samples.orEmpty()
            var aIdx = 0

            fun writeTranscodedSample(s: EncodedSample) {
                val rawPts = s.ptsUs + ptsShift
                if (rawPts < 0L) return
                val safePts = if (lastAudioPts != Long.MIN_VALUE && rawPts <= lastAudioPts) lastAudioPts + 1L else rawPts
                lastAudioPts = safePts
                info.offset = 0
                info.size = s.data.size
                info.presentationTimeUs = safePts
                info.flags = s.flags
                muxer.writeSampleData(transcodedAudioDst, ByteBuffer.wrap(s.data), info)
            }

            while (true) {
                val srcTrack = extractor.sampleTrackIndex
                if (srcTrack < 0) break
                val dstTrack = trackMap[srcTrack]
                if (dstTrack == null) {
                    extractor.advance()
                    continue
                }
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val rawPts = extractor.sampleTime + ptsShift
                if (rawPts >= 0L) {
                    // Interleave transcoded AAC frames up to this video/passthrough timestamp.
                    if (transcodedAudioDst >= 0) {
                        while (aIdx < aSamples.size && (aSamples[aIdx].ptsUs + ptsShift) <= rawPts) {
                            writeTranscodedSample(aSamples[aIdx++])
                        }
                    }
                    // Preserve original video PTS untouched so B-frame (HEVC/H.264) display order
                    // and ctts offsets remain exact.
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = rawPts
                    @Suppress("DEPRECATION")
                    info.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        MediaCodec.BUFFER_FLAG_KEY_FRAME
                    } else {
                        0
                    }
                    muxer.writeSampleData(dstTrack, buffer, info)
                }
                extractor.advance()
            }
            if (transcodedAudioDst >= 0) {
                while (aIdx < aSamples.size) {
                    writeTranscodedSample(aSamples[aIdx++])
                }
            }
            muxer.stop()
            true
        } catch (t: Throwable) {
            logWarn("remuxToMp4 failed for ${srcMov.name}", t)
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun encodeAudioTrackToAac(
        srcMov: File,
        trackIndex: Int,
        srcFmt: MediaFormat,
    ): EncodedAudioTrack? {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        return try {
            extractor.setDataSource(srcMov.absolutePath)
            extractor.selectTrack(trackIndex)

            val mime = srcFmt.getString(MediaFormat.KEY_MIME).orEmpty()
            var sampleRate = if (srcFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                srcFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            } else {
                44_100
            }
            var channelCount = if (srcFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                srcFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            } else {
                1
            }
            var pcmEncoding = if (srcFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                srcFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }

            val maxPcmBytes = 4 * 1024 * 1024
            val pcmOut = ByteArrayOutputStream()
            var firstPtsUs: Long? = null

            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                val cap = if (srcFmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    maxOf(256 * 1024, srcFmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                } else {
                    256 * 1024
                }
                val readBuf = ByteBuffer.allocate(cap)
                val tmp = ByteArray(cap)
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
                // Non-raw compressed audio (e.g. ALAC / IMA4) -> decode to PCM first.
                decoder = MediaCodec.createDecoderByType(mime)
                decoder.configure(srcFmt, null, null, 0)
                decoder.start()
                val decInfo = MediaCodec.BufferInfo()
                var decInDone = false
                var decOutDone = false
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!decOutDone && System.nanoTime() < deadline && pcmOut.size() < maxPcmBytes) {
                    if (!decInDone) {
                        val inIdx = decoder.dequeueInputBuffer(10_000)
                        if (inIdx >= 0) {
                            val inBuf = decoder.getInputBuffer(inIdx)!!
                            inBuf.clear()
                            val n = extractor.readSampleData(inBuf, 0)
                            if (n < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                decInDone = true
                            } else {
                                val pts = extractor.sampleTime
                                if (firstPtsUs == null) firstPtsUs = pts
                                decoder.queueInputBuffer(inIdx, 0, n, pts, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 10_000)
                    when {
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val of = decoder.outputFormat
                            if (of.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            if (of.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channelCount = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (of.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = of.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                        outIdx >= 0 -> {
                            if (decInfo.size > 0) {
                                val outBuf = decoder.getOutputBuffer(outIdx)!!
                                outBuf.position(decInfo.offset)
                                outBuf.limit(decInfo.offset + decInfo.size)
                                val chunk = ByteArray(decInfo.size)
                                outBuf.get(chunk)
                                appendPcm16(pcmOut, chunk, chunk.size, pcmEncoding)
                            }
                            decoder.releaseOutputBuffer(outIdx, false)
                            if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                decOutDone = true
                            }
                        }
                    }
                }
                runCatching { decoder.stop() }
                runCatching { decoder.release() }
                decoder = null
            }

            val pcmBytes = pcmOut.toByteArray()
            encodePcm16ToAac(pcmBytes, sampleRate, channelCount, firstPtsUs ?: 0L)
        } catch (t: Throwable) {
            logWarn("encodeAudioTrackToAac failed", t)
            null
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun encodePcm16ToAac(
        pcmBytes: ByteArray,
        sampleRate: Int,
        channelCount: Int,
        basePtsUs: Long,
    ): EncodedAudioTrack? {
        if (pcmBytes.isEmpty() || sampleRate <= 0 || channelCount <= 0) return null
        val frameBytes = channelCount * 2
        val alignedLen = (pcmBytes.size / frameBytes) * frameBytes
        if (alignedLen <= 0) return null

        var encoder: MediaCodec? = null
        return try {
            val encFmt = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                sampleRate,
                channelCount,
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, if (channelCount >= 2) 128_000 else 96_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65_536)
            }

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val encInfo = MediaCodec.BufferInfo()
            val samples = mutableListOf<EncodedSample>()
            var aacFormat: MediaFormat? = null
            var pcmPos = 0
            var framesFed = 0L
            var encInDone = false
            var encOutDone = false
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)

            while (!encOutDone && System.nanoTime() < deadline) {
                if (!encInDone) {
                    val inIdx = encoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = encoder.getInputBuffer(inIdx)!!
                        inBuf.clear()
                        val remaining = alignedLen - pcmPos
                        if (remaining <= 0) {
                            val eosPts = basePtsUs + (framesFed * 1_000_000L) / sampleRate
                            encoder.queueInputBuffer(inIdx, 0, 0, eosPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            encInDone = true
                        } else {
                            val maxChunk = (minOf(remaining, inBuf.capacity(), 16_384) / frameBytes) * frameBytes
                            val toWrite = if (maxChunk > 0) maxChunk else minOf(remaining, inBuf.capacity())
                            val ptsUs = basePtsUs + (framesFed * 1_000_000L) / sampleRate
                            inBuf.put(pcmBytes, pcmPos, toWrite)
                            encoder.queueInputBuffer(inIdx, 0, toWrite, ptsUs, 0)
                            pcmPos += toWrite
                            framesFed += (toWrite / frameBytes)
                        }
                    }
                }
                val outIdx = encoder.dequeueOutputBuffer(encInfo, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        aacFormat = encoder.outputFormat
                    }
                    outIdx >= 0 -> {
                        val isConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (!isConfig && encInfo.size > 0) {
                            val outBuf = encoder.getOutputBuffer(outIdx)!!
                            outBuf.position(encInfo.offset)
                            outBuf.limit(encInfo.offset + encInfo.size)
                            val data = ByteArray(encInfo.size)
                            outBuf.get(data)
                            val cleanFlags = encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()
                            samples += EncodedSample(data = data, ptsUs = encInfo.presentationTimeUs, flags = cleanFlags)
                        }
                        encoder.releaseOutputBuffer(outIdx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encOutDone = true
                        }
                    }
                }
            }

            val outFmt = aacFormat ?: return null
            if (samples.isEmpty()) return null
            EncodedAudioTrack(format = outFmt, samples = samples)
        } catch (t: Throwable) {
            logWarn("encodePcm16ToAac failed (sr=$sampleRate ch=$channelCount bytes=$alignedLen)", t)
            null
        } finally {
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
        }
    }

    // ── Pure-Kotlin QuickTime .MOV LPCM audio fallback parser ───────────────────

    private data class QtBox(val type: String, val dataStart: Long, val end: Long)
    private data class QtStscEntry(val firstChunk: Int, val samplesPerChunk: Int)
    private data class QtPcmDesc(
        val fourcc: String,
        val sampleRate: Int,
        val channels: Int,
        val bitsPerChannel: Int,
        val isFloat: Boolean,
        val isBigEndian: Boolean,
        val isSigned: Boolean,
        val bytesPerPacket: Int,
    )

    private fun extractQuickTimePcmToAac(srcMov: File): EncodedAudioTrack? {
        return try {
            RandomAccessFile(srcMov, "r").use { raf ->
                val fileLen = raf.length()
                val moov = findQtBox(raf, 0L, fileLen, "moov")
                if (moov == null) {
                    logInfo("QT fallback: no moov box in ${srcMov.name}")
                    return null
                }

                // Movie timescale from mvhd (used if edts/elst has an initial empty edit).
                var movieTimescale = 600L
                findQtBox(raf, moov.dataStart, moov.end, "mvhd")?.let { mvhd ->
                    raf.seek(mvhd.dataStart)
                    val ver = raf.readUnsignedByte()
                    raf.skipBytes(3)
                    if (ver == 1) {
                        raf.skipBytes(16)
                        movieTimescale = raf.readInt().toLong() and 0xFFFFFFFFL
                    } else {
                        raf.skipBytes(8)
                        movieTimescale = raf.readInt().toLong() and 0xFFFFFFFFL
                    }
                    if (movieTimescale <= 0L) movieTimescale = 600L
                }

                var result: EncodedAudioTrack? = null
                forEachQtBox(raf, moov.dataStart, moov.end) { trak ->
                    if (result != null || trak.type != "trak") return@forEachQtBox
                    val mdia = findQtBox(raf, trak.dataStart, trak.end, "mdia") ?: return@forEachQtBox
                    val hdlr = findQtBox(raf, mdia.dataStart, mdia.end, "hdlr") ?: return@forEachQtBox
                    if (hdlr.end - hdlr.dataStart < 12) return@forEachQtBox
                    raf.seek(hdlr.dataStart + 8)
                    val hType = readFourCc(raf)
                    if (hType != "soun") return@forEachQtBox

                    val minf = findQtBox(raf, mdia.dataStart, mdia.end, "minf") ?: return@forEachQtBox
                    val stbl = findQtBox(raf, minf.dataStart, minf.end, "stbl") ?: return@forEachQtBox
                    val stsd = findQtBox(raf, stbl.dataStart, stbl.end, "stsd") ?: return@forEachQtBox
                    val desc = parseQtSoundStsd(raf, stsd)
                    if (desc == null) {
                        logInfo("QT fallback: soun track present but not LPCM in ${srcMov.name}")
                        return@forEachQtBox
                    }
                    logInfo(
                        "QT fallback: soun fourcc=${desc.fourcc} sr=${desc.sampleRate} ch=${desc.channels} " +
                            "bits=${desc.bitsPerChannel} float=${desc.isFloat} be=${desc.isBigEndian} " +
                            "signed=${desc.isSigned} bpp=${desc.bytesPerPacket}"
                    )

                    val basePtsUs = parseQtInitialEmptyEditUs(raf, trak, movieTimescale)
                    val stscBox = findQtBox(raf, stbl.dataStart, stbl.end, "stsc") ?: return@forEachQtBox
                    val stszBox = findQtBox(raf, stbl.dataStart, stbl.end, "stsz") ?: return@forEachQtBox
                    val stcoBox = findQtBox(raf, stbl.dataStart, stbl.end, "stco")
                    val co64Box = findQtBox(raf, stbl.dataStart, stbl.end, "co64")
                    if (stcoBox == null && co64Box == null) return@forEachQtBox

                    // Read chunk offsets
                    val chunkOffsets: LongArray = if (stcoBox != null) {
                        raf.seek(stcoBox.dataStart + 4)
                        val count = raf.readInt().coerceIn(0, 200_000)
                        LongArray(count) { raf.readInt().toLong() and 0xFFFFFFFFL }
                    } else {
                        raf.seek(co64Box!!.dataStart + 4)
                        val count = raf.readInt().coerceIn(0, 200_000)
                        LongArray(count) { raf.readLong() }
                    }
                    if (chunkOffsets.isEmpty()) return@forEachQtBox

                    // Read stsc table
                    raf.seek(stscBox.dataStart + 4)
                    val stscCount = raf.readInt().coerceIn(0, 200_000)
                    val stsc = ArrayList<QtStscEntry>(stscCount)
                    for (k in 0 until stscCount) {
                        val fc = raf.readInt()
                        val spc = raf.readInt()
                        raf.readInt() // sample_description_index
                        stsc += QtStscEntry(fc, spc)
                    }
                    if (stsc.isEmpty()) return@forEachQtBox

                    // Read stsz header
                    raf.seek(stszBox.dataStart + 4)
                    val stszUniform = raf.readInt()
                    val stszCount = raf.readInt().coerceAtLeast(0)
                    val sampleSizes: IntArray? = if (stszUniform == 0) {
                        val n = stszCount.coerceAtMost(2_000_000)
                        IntArray(n) { raf.readInt().coerceAtLeast(0) }
                    } else {
                        null
                    }

                    val bytesPerFrame = maxOf(1, desc.channels * (desc.bitsPerChannel / 8))
                    val uniformBytesPerSample = when {
                        stszUniform <= 0 -> 0
                        stszUniform == 1 && desc.bytesPerPacket > 1 -> desc.bytesPerPacket
                        stszUniform == 1 && bytesPerFrame > 1 -> bytesPerFrame
                        else -> stszUniform
                    }

                    val maxPcmBytes = 4 * 1024 * 1024
                    val pcmOut = ByteArrayOutputStream()
                    var sampleCursor = 0
                    var stscIdx = 0

                    for (chunkIdx0 in chunkOffsets.indices) {
                        if (pcmOut.size() >= maxPcmBytes) break
                        val chunkNum1 = chunkIdx0 + 1
                        while (stscIdx + 1 < stsc.size && stsc[stscIdx + 1].firstChunk <= chunkNum1) {
                            stscIdx++
                        }
                        val spc = stsc[stscIdx].samplesPerChunk
                        if (spc <= 0) continue

                        val chunkByteLen: Int = if (sampleSizes == null) {
                            val remainSamples = (stszCount - sampleCursor).coerceAtLeast(0)
                            val countThisChunk = minOf(spc, remainSamples)
                            sampleCursor += countThisChunk
                            countThisChunk * uniformBytesPerSample
                        } else {
                            var sum = 0
                            for (j in 0 until spc) {
                                if (sampleCursor >= sampleSizes.size) break
                                sum += sampleSizes[sampleCursor++]
                            }
                            sum
                        }
                        if (chunkByteLen <= 0) continue

                        val off = chunkOffsets[chunkIdx0]
                        if (off < 0L || off >= fileLen) continue
                        val safeLen = minOf(chunkByteLen.toLong(), fileLen - off, (maxPcmBytes - pcmOut.size()).toLong()).toInt()
                        if (safeLen <= 0) continue

                        val raw = ByteArray(safeLen)
                        raf.seek(off)
                        raf.readFully(raw)
                        appendQtPcmTo16Le(pcmOut, raw, desc)
                    }

                    val pcmBytes = pcmOut.toByteArray()
                    logInfo("QT fallback: extracted ${pcmBytes.size} B PCM16 (basePtsUs=$basePtsUs)")
                    if (pcmBytes.isNotEmpty()) {
                        result = encodePcm16ToAac(pcmBytes, desc.sampleRate, desc.channels, basePtsUs)
                    }
                }
                result
            }
        } catch (t: Throwable) {
            logWarn("extractQuickTimePcmToAac failed", t)
            null
        }
    }

    private fun parseQtSoundStsd(raf: RandomAccessFile, stsd: QtBox): QtPcmDesc? {
        if (stsd.end - stsd.dataStart < 16) return null
        raf.seek(stsd.dataStart + 4)
        val entryCount = raf.readInt()
        if (entryCount <= 0) return null
        val entryStart = raf.filePointer
        val entrySize = raf.readInt().toLong() and 0xFFFFFFFFL
        val fourcc = readFourCc(raf)
        if (entrySize < 28 || entryStart + entrySize > stsd.end) return null

        val pcmFourccs = setOf("lpcm", "sowt", "twos", "raw ", "in24", "in32", "fl32", "fl64")
        if (fourcc !in pcmFourccs) {
            logInfo("QT fallback: soun stsd fourcc=$fourcc (not PCM)")
            return null
        }

        // Sound Sample Description header: +8..+13 reserved(6), +14..+15 dataRefIdx(2), +16..+17 version(2)
        raf.seek(entryStart + 16)
        val version = raf.readUnsignedShort()
        return if (version == 2 && entrySize >= 72) {
            raf.seek(entryStart + 40)
            val srDouble = java.lang.Double.longBitsToDouble(raf.readLong())
            val channels = raf.readInt()
            raf.readInt() // always 0x7F000000
            val bits = raf.readInt()
            val flags = raf.readInt()
            val bpp = raf.readInt()
            val sr = srDouble.toInt()
            if (sr <= 0 || channels !in 1..8 || bits !in setOf(8, 16, 24, 32, 64)) return null
            QtPcmDesc(
                fourcc = fourcc,
                sampleRate = sr,
                channels = channels,
                bitsPerChannel = bits,
                isFloat = (flags and 0x01) != 0,
                isBigEndian = (flags and 0x02) != 0,
                isSigned = (flags and 0x04) != 0,
                bytesPerPacket = if (bpp > 0) bpp else channels * (bits / 8),
            )
        } else {
            // Version 0 or 1 Sound Sample Description
            raf.seek(entryStart + 24)
            val channels = raf.readUnsignedShort()
            val bitsRaw = raf.readUnsignedShort()
            raf.skipBytes(4) // compressionId(2) + packetSize(2)
            val srFixed = raf.readInt()
            val sr = srFixed ushr 16
            val bits = when (fourcc) {
                "raw " -> 8
                "in24" -> 24
                "in32", "fl32" -> 32
                "fl64" -> 64
                else -> if (bitsRaw in setOf(8, 16, 24, 32)) bitsRaw else 16
            }
            if (sr <= 0 || channels !in 1..8) return null
            QtPcmDesc(
                fourcc = fourcc,
                sampleRate = sr,
                channels = channels,
                bitsPerChannel = bits,
                isFloat = fourcc == "fl32" || fourcc == "fl64",
                isBigEndian = fourcc in setOf("twos", "in24", "in32", "fl32", "fl64"),
                isSigned = fourcc != "raw ",
                bytesPerPacket = channels * (bits / 8),
            )
        }
    }

    private fun parseQtInitialEmptyEditUs(raf: RandomAccessFile, trak: QtBox, movieTimescale: Long): Long {
        val edts = findQtBox(raf, trak.dataStart, trak.end, "edts") ?: return 0L
        val elst = findQtBox(raf, edts.dataStart, edts.end, "elst") ?: return 0L
        if (elst.end - elst.dataStart < 20) return 0L
        raf.seek(elst.dataStart)
        val ver = raf.readUnsignedByte()
        raf.skipBytes(3)
        val count = raf.readInt()
        if (count <= 0) return 0L
        val segDur: Long
        val mediaTime: Long
        if (ver == 1) {
            segDur = raf.readLong()
            mediaTime = raf.readLong()
        } else {
            segDur = raf.readInt().toLong() and 0xFFFFFFFFL
            mediaTime = raf.readInt().toLong()
        }
        return if (mediaTime == -1L && segDur > 0L) {
            (segDur * 1_000_000L) / movieTimescale
        } else {
            0L
        }
    }

    private fun appendQtPcmTo16Le(out: ByteArrayOutputStream, raw: ByteArray, desc: QtPcmDesc) {
        val len = raw.size
        when {
            desc.bitsPerChannel == 16 && !desc.isFloat && desc.isSigned && !desc.isBigEndian -> {
                out.write(raw, 0, len and 1.inv())
            }
            desc.bitsPerChannel == 16 && !desc.isFloat && desc.isSigned && desc.isBigEndian -> {
                var i = 0
                while (i + 1 < len) {
                    out.write(raw[i + 1].toInt() and 0xFF)
                    out.write(raw[i].toInt() and 0xFF)
                    i += 2
                }
            }
            desc.bitsPerChannel == 8 -> {
                for (i in 0 until len) {
                    val v = if (desc.isSigned) raw[i].toInt() shl 8 else ((raw[i].toInt() and 0xFF) - 128) shl 8
                    out.write(v and 0xFF)
                    out.write((v shr 8) and 0xFF)
                }
            }
            desc.bitsPerChannel == 24 && !desc.isFloat -> {
                var i = 0
                while (i + 2 < len) {
                    if (desc.isBigEndian) {
                        out.write(raw[i + 1].toInt() and 0xFF)
                        out.write(raw[i].toInt() and 0xFF)
                    } else {
                        out.write(raw[i + 1].toInt() and 0xFF)
                        out.write(raw[i + 2].toInt() and 0xFF)
                    }
                    i += 3
                }
            }
            desc.bitsPerChannel == 32 && !desc.isFloat -> {
                var i = 0
                while (i + 3 < len) {
                    if (desc.isBigEndian) {
                        out.write(raw[i + 1].toInt() and 0xFF)
                        out.write(raw[i].toInt() and 0xFF)
                    } else {
                        out.write(raw[i + 2].toInt() and 0xFF)
                        out.write(raw[i + 3].toInt() and 0xFF)
                    }
                    i += 4
                }
            }
            desc.bitsPerChannel == 32 && desc.isFloat -> {
                val order = if (desc.isBigEndian) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
                val bb = ByteBuffer.wrap(raw, 0, len and 3.inv()).order(order)
                while (bb.remaining() >= 4) {
                    val s = (bb.float.coerceIn(-1f, 1f) * 32767f).toInt()
                    out.write(s and 0xFF)
                    out.write((s shr 8) and 0xFF)
                }
            }
            else -> {
                out.write(raw, 0, len and 1.inv())
            }
        }
    }

    private fun readFourCc(raf: RandomAccessFile): String {
        val b = ByteArray(4)
        raf.readFully(b)
        return String(b, Charsets.ISO_8859_1)
    }

    private fun findQtBox(raf: RandomAccessFile, start: Long, end: Long, want: String): QtBox? {
        var found: QtBox? = null
        forEachQtBox(raf, start, end) { box ->
            if (found == null && box.type == want) found = box
        }
        return found
    }

    private fun forEachQtBox(raf: RandomAccessFile, start: Long, end: Long, body: (QtBox) -> Unit) {
        var pos = start
        while (pos + 8 <= end) {
            raf.seek(pos)
            val size32 = raf.readInt().toLong() and 0xFFFFFFFFL
            val type = readFourCc(raf)
            val headerSize: Long
            val boxSize: Long
            when (size32) {
                0L -> {
                    headerSize = 8L
                    boxSize = end - pos
                }
                1L -> {
                    if (pos + 16 > end) break
                    headerSize = 16L
                    boxSize = raf.readLong()
                }
                else -> {
                    headerSize = 8L
                    boxSize = size32
                }
            }
            if (boxSize < headerSize || pos + boxSize > end) break
            body(QtBox(type, pos + headerSize, pos + boxSize))
            pos += boxSize
        }
    }

    private fun appendPcm16(out: ByteArrayOutputStream, src: ByteArray, len: Int, encoding: Int) {
        when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> {
                out.write(src, 0, len and 1.inv())
            }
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
                    // Signed 24-bit LE -> top 16 bits are bytes [i+1, i+2]
                    out.write(src[i + 1].toInt() and 0xFF)
                    out.write(src[i + 2].toInt() and 0xFF)
                    i += 3
                }
            }
            AudioFormat.ENCODING_PCM_32BIT -> {
                var i = 0
                while (i + 3 < len) {
                    // Signed 32-bit LE -> top 16 bits are bytes [i+2, i+3]
                    out.write(src[i + 2].toInt() and 0xFF)
                    out.write(src[i + 3].toInt() and 0xFF)
                    i += 4
                }
            }
            AudioFormat.ENCODING_PCM_FLOAT -> {
                val bb = ByteBuffer.wrap(src, 0, len and 3.inv()).order(ByteOrder.LITTLE_ENDIAN)
                while (bb.remaining() >= 4) {
                    val f = bb.float.coerceIn(-1f, 1f)
                    val s = (f * 32767f).toInt()
                    out.write(s and 0xFF)
                    out.write((s shr 8) and 0xFF)
                }
            }
            else -> {
                out.write(src, 0, len and 1.inv())
            }
        }
    }

    private fun convertHeicToJpeg(srcHeic: File, dstJpg: File): Boolean {
        return try {
            val source = ImageDecoder.createSource(srcHeic)
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = false
            }
            FileOutputStream(dstJpg).use { fos ->
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, fos)) {
                    bitmap.recycle()
                    return false
                }
            }
            bitmap.recycle()

            runCatching {
                val srcExif = ExifInterface(srcHeic.absolutePath)
                val dstExif = ExifInterface(dstJpg.absolutePath)
                var copied = false
                for (tag in COPY_EXIF_TAGS) {
                    val v = srcExif.getAttribute(tag)
                    if (!v.isNullOrEmpty()) {
                        dstExif.setAttribute(tag, v)
                        copied = true
                    }
                }
                if (copied) dstExif.saveAttributes()
            }.onFailure {
                Log.w(TAG, "EXIF copy warning for ${srcHeic.name}: ${it.message}")
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "convertHeicToJpeg failed for ${srcHeic.name}", t)
            false
        }
    }

    private fun muxMotionPhotoJpeg(
        srcJpg: File,
        mp4File: File,
        outFile: File,
        ptsUs: Long,
    ): Boolean {
        val mp4Len = mp4File.length()
        if (mp4Len <= 0L) return false
        val jpegBytes = srcJpg.readBytes()
        if (jpegBytes.size < 4 || jpegBytes[0] != 0xFF.toByte() || jpegBytes[1] != 0xD8.toByte()) {
            return false
        }

        val xmpXml = buildMotionPhotoXmp(mp4Len, ptsUs).toByteArray(Charsets.UTF_8)
        val xmpSegLen = 2 + XMP_HEADER.size + xmpXml.size
        if (xmpSegLen > 65535) return false

        val headerOut = ByteArrayOutputStream(jpegBytes.size + xmpSegLen + 16)
        // SOI
        headerOut.write(0xFF)
        headerOut.write(0xD8)

        var pos = 2
        var xmpWritten = false

        fun writeXmpSegment() {
            if (xmpWritten) return
            headerOut.write(0xFF)
            headerOut.write(0xE1)
            headerOut.write((xmpSegLen ushr 8) and 0xFF)
            headerOut.write(xmpSegLen and 0xFF)
            headerOut.write(XMP_HEADER)
            headerOut.write(xmpXml)
            xmpWritten = true
        }

        while (pos < jpegBytes.size) {
            if (jpegBytes[pos] != 0xFF.toByte()) return false
            while (pos < jpegBytes.size && jpegBytes[pos] == 0xFF.toByte()) pos++
            if (pos >= jpegBytes.size) return false
            val marker = jpegBytes[pos].toInt() and 0xFF
            pos++

            if (marker == 0xD9) {
                writeXmpSegment()
                headerOut.write(0xFF)
                headerOut.write(0xD9)
                pos = jpegBytes.size
                break
            }
            if (marker == 0x00 || marker in 0xD0..0xD8) {
                headerOut.write(0xFF)
                headerOut.write(marker)
                continue
            }
            if (pos + 2 > jpegBytes.size) return false
            val segLen = ((jpegBytes[pos].toInt() and 0xFF) shl 8) or (jpegBytes[pos + 1].toInt() and 0xFF)
            if (segLen < 2 || pos + segLen > jpegBytes.size) return false

            if (marker == 0xDA) {
                // Ensure XMP precedes Start of Scan
                writeXmpSegment()
                // Copy SOS header + entropy scan cleanly up to primary JPEG EOI (FF D9)
                val eoiEnd = findPrimaryJpegEnd(jpegBytes, pos + segLen) ?: return false
                headerOut.write(0xFF)
                headerOut.write(0xDA)
                headerOut.write(jpegBytes, pos, eoiEnd - pos)
                pos = eoiEnd
                break
            }

            // Preserve APP0 and Exif APP1 before inserting Motion Photo XMP; skip any older XMP APP1.
            val payloadStart = pos + 2
            val payloadLen = segLen - 2
            val isXmpApp1 = marker == 0xE1 &&
                payloadLen >= XMP_HEADER.size &&
                bytesMatchPrefix(jpegBytes, payloadStart, XMP_HEADER)
            if (!isXmpApp1) {
                headerOut.write(0xFF)
                headerOut.write(marker)
                headerOut.write(jpegBytes, pos, segLen)
            }
            val isApp0 = marker == 0xE0
            val isExif = marker == 0xE1 &&
                payloadLen >= EXIF_HEADER.size &&
                bytesMatchPrefix(jpegBytes, payloadStart, EXIF_HEADER)
            if (!isApp0 && !isExif && !isXmpApp1) {
                writeXmpSegment()
            }
            pos += segLen
        }

        if (!xmpWritten) return false
        val primaryJpeg = headerOut.toByteArray()
        if (primaryJpeg.size < 4 ||
            primaryJpeg[primaryJpeg.size - 2] != 0xFF.toByte() ||
            primaryJpeg[primaryJpeg.size - 1] != 0xD9.toByte()
        ) {
            return false
        }

        FileOutputStream(outFile).use { fos ->
            fos.write(primaryJpeg)
            FileInputStream(mp4File).use { mp4In ->
                mp4In.copyTo(fos)
            }
        }
        return true
    }

    private fun findPrimaryJpegEnd(data: ByteArray, scanStart: Int): Int? {
        var i = scanStart
        while (i + 1 < data.size) {
            if (data[i] == 0xFF.toByte()) {
                val next = data[i + 1].toInt() and 0xFF
                when {
                    next == 0x00 || next in 0xD0..0xD7 -> i += 2
                    next == 0xFF -> i += 1
                    next == 0xD9 -> return i + 2
                    else -> {
                        // Unexpected marker in entropy stream; validate if another segment or EOI follows
                        i += 2
                    }
                }
            } else {
                i++
            }
        }
        return if (data.size >= 2 &&
            data[data.size - 2] == 0xFF.toByte() &&
            data[data.size - 1] == 0xD9.toByte()
        ) {
            data.size
        } else {
            null
        }
    }

    private fun bytesMatchPrefix(data: ByteArray, offset: Int, prefix: ByteArray): Boolean {
        if (offset + prefix.size > data.size) return false
        for (i in prefix.indices) {
            if (data[offset + i] != prefix[i]) return false
        }
        return true
    }

    private fun buildMotionPhotoXmp(mp4Bytes: Long, ptsUs: Long): String = """
        <x:xmpmeta xmlns:x="adobe:ns:meta/" x:xmptk="Adobe XMP Core 5.1.0-jc003">
          <rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#">
            <rdf:Description rdf:about=""
                xmlns:GCamera="http://ns.google.com/photos/1.0/camera/"
                xmlns:Container="http://ns.google.com/photos/1.0/container/"
                xmlns:Item="http://ns.google.com/photos/1.0/container/item/"
              GCamera:MotionPhoto="1"
              GCamera:MotionPhotoVersion="1"
              GCamera:MotionPhotoPresentationTimestampUs="$ptsUs">
              <Container:Directory>
                <rdf:Seq>
                  <rdf:li rdf:parseType="Resource">
                    <Container:Item
                      Item:Mime="image/jpeg"
                      Item:Semantic="Primary"/>
                  </rdf:li>
                  <rdf:li rdf:parseType="Resource">
                    <Container:Item
                      Item:Mime="video/mp4"
                      Item:Semantic="MotionPhoto"
                      Item:Length="$mp4Bytes"
                      Item:Padding="0"/>
                  </rdf:li>
                </rdf:Seq>
              </Container:Directory>
            </rdf:Description>
          </rdf:RDF>
        </x:xmpmeta>
    """.trimIndent()

    private fun installConvertedOutputViaSu(
        stagedOut: File,
        destDir: String,
        desiredName: String,
        deleteOriginals: List<String>,
    ): String? {
        val stem = desiredName.substringBeforeLast('.')
        val ext = desiredName.substringAfterLast('.', "jpg")
        val sb = StringBuilder()
        sb.append("DEST_DIR=").append(shellQuote(destDir)).append('\n')
        sb.append("SRC=").append(shellQuote(stagedOut.absolutePath)).append('\n')
        sb.append("STEM=").append(shellQuote(stem)).append('\n')
        sb.append("EXT=").append(shellQuote(ext)).append('\n')
        sb.append("APP=").append(shellQuote(BuildConfig.APPLICATION_ID.ifEmpty { "com.th0rgal.razrairdrop" })).append('\n')
        sb.append(
            """
            mkdir -p "${'$'}DEST_DIR" 2>/dev/null || true
            n=0
            while [ "${'$'}n" -lt 1000 ]; do
              if [ "${'$'}n" -eq 0 ]; then
                cand="${'$'}DEST_DIR/${'$'}STEM.${'$'}EXT"
              else
                cand="${'$'}DEST_DIR/${'$'}STEM (${'$'}n).${'$'}EXT"
              fi
              [ ! -e "${'$'}cand" ] && break
              n=$((n + 1))
            done
            cp -f "${'$'}SRC" "${'$'}cand" || exit 1
            dir_owner=$(stat -c '%u:%g' "${'$'}DEST_DIR" 2>/dev/null || echo '0:0')
            chown "${'$'}dir_owner" "${'$'}cand" 2>/dev/null || true
            chmod 0660 "${'$'}cand" 2>/dev/null || true
            """.trimIndent()
        ).append('\n')

        for (orig in deleteOriginals) {
            val qOrig = shellQuote(orig)
            val storageOrig = orig
                .replaceFirst(Regex("^/sdcard/"), "/storage/emulated/0/")
                .replaceFirst(Regex("^/data/media/0/"), "/storage/emulated/0/")
            val qMedia = storageOrig.replace("'", "''")
            sb.append("rm -rf ").append(qOrig).append('\n')
            sb.append("content delete --uri content://media/external/file --where ")
                .append(shellQuote("_data='$qMedia' OR _data LIKE '$qMedia/%'"))
                .append(" </dev/null >/dev/null 2>&1 || true\n")
        }

        sb.append(
            """
            uri=$(printf '%s' "${'$'}cand" | sed 's/%/%25/g; s/ /%20/g; s/#/%23/g; s/?/%3F/g')
            am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d "file://${'$'}uri" </dev/null >/dev/null 2>&1 || true
            media_p=$(printf '%s' "${'$'}cand" | sed 's#^/sdcard/#/storage/emulated/0/#; s#^/data/media/0/#/storage/emulated/0/#')
            q_media=$(printf '%s' "${'$'}media_p" | sed "s/'/''/g")
            try=0
            while [ "${'$'}try" -lt 6 ]; do
              sleep 0.5 2>/dev/null || sleep 1
              content update --uri content://media/external/file --bind "owner_package_name:s:${'$'}APP" --where "_data='${'$'}q_media'" </dev/null >/dev/null 2>&1 || true
              if content query --uri content://media/external/file --projection owner_package_name --where "_data='${'$'}q_media'" </dev/null 2>/dev/null | grep -q "owner_package_name=${'$'}APP"; then
                break
              fi
              try=$((try + 1))
            done
            printf '%s\n' "${'$'}cand"
            """.trimIndent()
        ).append('\n')

        val out = runSuScript(sb.toString(), timeoutSec = 20) ?: return null
        return out.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("/") }
    }

    private object BuildConfig {
        const val APPLICATION_ID = "com.th0rgal.razrairdrop"
    }

    private fun runSuScript(script: String, timeoutSec: Long): String? {
        return try {
            val proc = ProcessBuilder("su", "-c", script).start()
            runCatching { proc.outputStream.close() }
            val out = ByteArrayOutputStream()
            val err = ByteArrayOutputStream()
            val tOut = thread(isDaemon = true, name = "mp-su-out") { runCatching { proc.inputStream.copyTo(out) } }
            val tErr = thread(isDaemon = true, name = "mp-su-err") { runCatching { proc.errorStream.copyTo(err) } }
            val done = proc.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!done) runCatching { proc.destroyForcibly() }
            tOut.join(1_500)
            tErr.join(300)
            runCatching { proc.inputStream.close() }
            runCatching { proc.errorStream.close() }
            val stdout = synchronized(out) { out.toString(Charsets.UTF_8.name()) }
            val stderr = synchronized(err) { err.toString(Charsets.UTF_8.name()) }
            if (!done) {
                Log.w(TAG, "su helper timed out")
                null
            } else if (proc.exitValue() != 0) {
                Log.w(TAG, "su helper failed (${proc.exitValue()}): $stderr")
                null
            } else {
                stdout
            }
        } catch (t: Throwable) {
            Log.w(TAG, "runSuScript failed", t)
            null
        }
    }

    private fun sanitizeStoragePath(path: String): String? {
        val trimmed = path.trim().trimEnd('/')
        if (trimmed.isEmpty() || '\u0000' in trimmed || ".." in trimmed.split('/')) return null
        val norm = trimmed.replaceFirst(Regex("^/storage/emulated/0/"), "/sdcard/")
        return if (norm.startsWith("/sdcard/") || norm.startsWith("/data/media/0/")) norm else null
    }

    private fun extOf(path: String): String =
        path.substringAfterLast('/', path).substringAfterLast('.', "").lowercase(Locale.US)

    private fun isImagePath(path: String): Boolean = extOf(path) in IMAGE_EXTS
    private fun isVideoPath(path: String): Boolean = extOf(path) in VIDEO_EXTS
    private fun isBundlePath(path: String): Boolean = extOf(path) in BUNDLE_EXTS

    private fun baseStem(path: String): String =
        path.substringAfterLast('/', path).substringBeforeLast('.')

    private fun normalizedStem(path: String): String =
        baseStem(path)
            .replace(Regex("""\s*\(\d+\)$"""), "")
            .lowercase(Locale.US)

    private fun buildMvimgFileName(stem: String): String {
        val clean = stem.replace(Regex("""\s*\(\d+\)$"""), "").ifBlank { "LivePhoto" }
        val mvStem = if (clean.startsWith("IMG_", ignoreCase = true)) {
            "MVIMG_" + clean.substring(4)
        } else if (clean.startsWith("MVIMG_", ignoreCase = true)) {
            clean
        } else {
            "MVIMG_$clean"
        }
        return "$mvStem.jpg"
    }

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"
}
