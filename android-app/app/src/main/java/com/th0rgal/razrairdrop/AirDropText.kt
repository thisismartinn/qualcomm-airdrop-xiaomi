package com.th0rgal.razrairdrop

/**
 * Turns the raw strings owly/airdropd print into text fit for a notification.
 *
 *  sender: `"iPhone 8" ("iPhone")`                      -> `iPhone 8`
 *  file:   `"IMG_3495.PNG" public.png 7187485 bytes`    -> name `IMG_3495.PNG`, kind `photo`, size `6.9 MB`
 *
 * Every function is a no-op on input that is already clean.
 */
object AirDropText {
    data class FileInfo(val name: String, val kind: String, val size: String)

    fun sender(raw: String): String {
        val s = raw.trim()
        Regex("^[\"\u201c](.+?)[\"\u201d]").find(s)?.let { return it.groupValues[1].trim() }
        return s.replace(Regex("\\s*\\([^)]*\\)\\s*$"), "").trim('"', '\u201c', '\u201d', ' ').ifBlank { s }
    }

    fun file(raw: String): FileInfo {
        val s = raw.trim()
        val quoted = Regex("^[\"\u201c](.+?)[\"\u201d]\\s*(.*)$").find(s)
        val name = (quoted?.groupValues?.get(1) ?: s.substringBefore(" public.").trim('"', ' ')).ifBlank { "file" }
        val rest = quoted?.groupValues?.get(2).orEmpty()
        val uti = Regex("public\\.[a-z0-9.\\-]+", RegexOption.IGNORE_CASE).find(rest)?.value?.lowercase().orEmpty()
        val bytes = Regex("(\\d+)\\s+bytes?", RegexOption.IGNORE_CASE).find(rest)?.groupValues?.get(1)?.toLongOrNull()
        return FileInfo(name, kind(uti, name), bytes?.let(::humanSize).orEmpty())
    }

    private fun kind(uti: String, name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return when {
            uti.contains("image") || uti in setOf("public.jpeg", "public.png", "public.heic", "public.tiff", "public.gif") ||
                ext in setOf("jpg", "jpeg", "png", "heic", "heif", "gif", "webp", "dng") -> "photo"
            uti.contains("movie") || uti.contains("video") || ext in setOf("mov", "mp4", "m4v", "mkv", "webm") -> "video"
            ext == "pdf" -> "document"
            else -> "file"
        }
    }

    fun article(kind: String) = if (kind == "file" || kind == "document" || kind == "photo" || kind == "video") "a $kind" else "a file"

    fun countLabel(kind: String, count: Int): String {
        if (count <= 1) return article(kind)
        val plural = when (kind) {
            "photo" -> "photos"
            "video" -> "videos"
            "document" -> "documents"
            else -> "files"
        }
        return "$count $plural"
    }

    fun humanSize(bytes: Long): String = when {
        bytes >= 1_048_576L * 1024 -> "%.1f GB".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> "%.1f MB".format(bytes / 1_048_576.0)
        bytes >= 1024L -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    /**
     * `"3.1 MB / 6.8 MB · 450 KB/s · 12 s left"` (airdropd's detail) -> `"3.1 of 6.8 MB · 450 KB/s · 12 s left"`.
     * Only the leading "cur / total" part is rewritten; anything else is returned unchanged.
     */
    fun progressDetail(detail: String): String {
        val parts = detail.trim().split("\u00b7").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return detail
        val m = Regex("^([0-9.]+)\\s*(B|KB|MB|GB)?\\s*/\\s*([0-9.]+)\\s*(B|KB|MB|GB)$").find(parts[0])
            ?: return detail
        val (cur, curUnit, tot, totUnit) = m.destructured
        val head = if (curUnit.isEmpty() || curUnit == totUnit) "$cur of $tot $totUnit" else "$cur $curUnit of $tot $totUnit"
        return (listOf(head) + parts.drop(1)).joinToString(" \u00b7 ")
    }

    fun rate(bytesPerSec: Long): String =
        if (bytesPerSec >= 1_048_576) "%.1f MB/s".format(bytesPerSec / 1_048_576.0) else "${bytesPerSec / 1024} KB/s"

    fun eta(seconds: Long): String = when {
        seconds >= 600 -> "10+ min"
        seconds >= 60 -> "${seconds / 60} min ${seconds % 60} s"
        else -> "$seconds s"
    }
}
