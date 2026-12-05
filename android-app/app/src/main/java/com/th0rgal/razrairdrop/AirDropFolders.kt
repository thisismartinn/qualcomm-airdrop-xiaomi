package com.th0rgal.razrairdrop

import android.app.DownloadManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract

/** Helpers for showing where received files are saved and opening that folder. */
object AirDropFolders {
    private const val DEFAULT_DIR = "/sdcard/Download/AirDrop"

    /** "/sdcard/Download/AirDrop" -> "Download/AirDrop" */
    fun friendly(dir: String): String {
        val d = dir.trim().trimEnd('/')
        return when {
            d == "/sdcard" || d == "/storage/emulated/0" -> "Internal storage"
            d.startsWith("/sdcard/") -> d.removePrefix("/sdcard/")
            d.startsWith("/storage/emulated/0/") -> d.removePrefix("/storage/emulated/0/")
            else -> d
        }
    }

    /** Intent that opens [dir] in the system Files app, falling back to the Downloads view. */
    fun openIntent(context: Context, dir: String): Intent {
        val rel = friendly(dir.ifBlank { DEFAULT_DIR })
        val uri: Uri = DocumentsContract.buildDocumentUri(
            "com.android.externalstorage.documents", "primary:$rel"
        )
        val view = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return if (view.resolveActivity(context.packageManager) != null) view
        else Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    fun openPendingIntent(context: Context, dir: String, requestCode: Int): PendingIntent =
        PendingIntent.getActivity(
            context, requestCode, openIntent(context, dir),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
}
