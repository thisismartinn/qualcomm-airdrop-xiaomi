package com.th0rgal.razrairdrop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class AirDropBroadcastReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "AirDropReceiver"
        const val ACTION_STATE_CHANGED = "com.th0rgal.razrairdrop.ACTION_STATE_CHANGED"
        const val ACTION_INCOMING_REQUEST = "com.th0rgal.razrairdrop.ACTION_INCOMING_REQUEST"
        const val ACTION_ACCEPT_REQUEST = "com.th0rgal.razrairdrop.ACTION_ACCEPT_REQUEST"
        const val ACTION_DECLINE_REQUEST = "com.th0rgal.razrairdrop.ACTION_DECLINE_REQUEST"
        /** Broadcast by airdropd for auto-mode receiving (stage=transfer|done|hide). */
        const val ACTION_TRANSFER_PROGRESS = "com.th0rgal.razrairdrop.ACTION_TRANSFER_PROGRESS"
        const val ACTION_TURN_OFF = "com.th0rgal.razrairdrop.ACTION_TURN_OFF"
        const val ACTION_EXTEND = "com.th0rgal.razrairdrop.ACTION_EXTEND_EVERYONE"
        const val ACTION_DISMISS_LIVE = "com.th0rgal.razrairdrop.ACTION_DISMISS_LIVE"
        const val ACTION_OPEN_SAVED = "com.th0rgal.razrairdrop.ACTION_OPEN_SAVED"
        const val ACTION_SHARE_SAVED = "com.th0rgal.razrairdrop.ACTION_SHARE_SAVED"
        const val ACTION_DISMISS_DONE = "com.th0rgal.razrairdrop.ACTION_DISMISS_DONE"
        const val ACTION_DEMOTE_DONE = "com.th0rgal.razrairdrop.ACTION_DEMOTE_DONE"
        const val CHANNEL_ID = "airdrop_incoming_v2"
        private const val LEGACY_CHANNEL_ID = "airdrop_incoming"
        private const val NOTIF_ID = 8771

        /** Creates the incoming-request channel (HIGH: heads-up + sound) and drops the old one. */
        fun ensureIncomingChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.deleteNotificationChannel(LEGACY_CHANNEL_ID)
            val audioAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Incoming AirDrop requests", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Heads-up prompt to accept or decline incoming AirDrop transfers"
                    enableVibration(true)
                    setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION), audioAttrs)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    setBypassDnd(false)
                },
            )
        }

        /** True when the system (or the user) has lowered the incoming channel below heads-up level. */
        fun incomingChannelDemoted(context: Context): Boolean {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = nm.getNotificationChannel(CHANNEL_ID) ?: return false
            return ch.importance < NotificationManager.IMPORTANCE_HIGH
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        when (intent.action) {
            ACTION_STATE_CHANGED -> {
                val cached = AirDropController.readCachedState()
                if (cached != null) {
                    AirDropBleWake.setDiscoverableActive(appCtx, cached.discoverable)
                    if (!cached.discoverable) AirDropLiveAlert.hide(appCtx)
                    else AirDropWakeService.refresh(appCtx)
                    AirDropTransferService.sweepStale(appCtx)
                    if (cached.pendingRequest.isBlank()) {
                        NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                    }
                } else {
                    val pending = goAsync()
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            val state = AirDropController.getStatus()
                            AirDropBleWake.setDiscoverableActive(appCtx, state.discoverable)
                            if (!state.discoverable) AirDropLiveAlert.hide(appCtx)
                            if (state.pendingRequest.isBlank()) {
                                NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                            }
                        } finally {
                            pending.finish()
                        }
                    }
                }
                AirDropController.requestTileSync(appCtx)
            }
            ACTION_INCOMING_REQUEST -> {
                val summary = intent.getStringExtra("summary")
                    ?.takeIf { it.isNotBlank() }
                    ?: "Incoming AirDrop transfer"
                Log.i(TAG, "Incoming AirDrop request: $summary")
                val thumb = AirDropThumb.load(intent.getStringExtra("thumb"))
                val count = intent.getIntExtra("count", 0)
                val totalBytes = intent.getLongExtra("total_bytes", 0L)
                showIncomingNotification(appCtx, summary, thumb, count, totalBytes)
                AirDropController.requestTileSync(appCtx)
            }
            ACTION_TRANSFER_PROGRESS -> {
                // Fired by airdropd for auto-mode/ask-accept receiving.
                // Drives the Live Update notification through transfer → done → hide.
                val stage    = intent.getStringExtra("stage")?.lowercase() ?: "hide"
                val sender   = intent.getStringExtra("sender")?.takeIf { it.isNotBlank() } ?: "Unknown"
                val file     = intent.getStringExtra("file")?.takeIf { it.isNotBlank() } ?: "file"
                val progress = intent.getIntExtra("progress", -1)
                val detail   = intent.getStringExtra("detail").orEmpty()
                val dir      = intent.getStringExtra("dir").orEmpty()
                val savedPath = intent.getStringExtra("path").orEmpty()
                val thumbBmp = AirDropThumb.load(intent.getStringExtra("thumb"))
                Log.i(TAG, "Transfer progress: stage=$stage sender=$sender file=$file pct=$progress detail=$detail")
                when (stage) {
                    "transfer" -> AirDropLiveAlert.showProgress(appCtx, sender, file, progress, detail, thumbBmp)
                    "done" -> postDone(appCtx, goAsync(), sender, file, detail, dir, savedPath,
                        intent.getStringExtra("thumb").orEmpty(), promoted = true)
                    else -> AirDropLiveAlert.hide(appCtx)  // "hide" or unknown
                }
            }
            ACTION_DISMISS_LIVE -> AirDropLiveAlert.hide(appCtx)
            ACTION_DISMISS_DONE -> AirDropLiveAlert.hideDone(appCtx)
            ACTION_DEMOTE_DONE -> {
                if (AirDropLiveAlert.doneStillShown(appCtx)) {
                    postDone(
                        appCtx, goAsync(),
                        intent.getStringExtra("sender").orEmpty(), intent.getStringExtra("file").orEmpty(),
                        intent.getStringExtra("detail").orEmpty(), intent.getStringExtra("dir").orEmpty(),
                        intent.getStringExtra("path").orEmpty(), intent.getStringExtra("thumb").orEmpty(),
                        promoted = false,
                    )
                }
            }
            ACTION_OPEN_SAVED, ACTION_SHARE_SAVED -> {
                val path = intent.getStringExtra("path").orEmpty()
                val share = intent.action == ACTION_SHARE_SAVED
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ok = AirDropController.openSaved(path, share)
                        Log.i(TAG, "openSaved share=$share ok=$ok path=$path")
                        // Collapse the chip once the user acted on it.
                        AirDropLiveAlert.hideDone(appCtx)
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_TURN_OFF, ACTION_EXTEND -> {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        if (intent.action == ACTION_TURN_OFF) {
                            AirDropController.setMode(ReceiveMode.OFF, appCtx)
                        } else {
                            AirDropController.everyone(10, appCtx)
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_ACCEPT_REQUEST -> {
                Log.i(TAG, "User tapped Accept on incoming AirDrop notification")
                val pending = goAsync()
                NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ok = AirDropController.acceptIncoming(appCtx)
                        Log.i(TAG, "acceptIncoming result=$ok")
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_DECLINE_REQUEST -> {
                Log.i(TAG, "User tapped Decline on incoming AirDrop notification")
                val pending = goAsync()
                NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val ok = AirDropController.declineIncoming(appCtx)
                        Log.i(TAG, "declineIncoming result=$ok")
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }

    private fun actionNoAuth(title: String, pi: PendingIntent) =
        NotificationCompat.Action.Builder(0, title, pi).setAuthenticationRequired(false).build()

    /** Builds the preview (offer thumbnail, else a root-read copy of the saved image) and posts the done notice. */
    private fun postDone(
        appCtx: Context, pending: PendingResult, sender: String, file: String, detail: String,
        dir: String, savedPath: String, thumbPath: String, promoted: Boolean,
    ) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                var finalPath = savedPath
                var finalDir = dir
                var finalFile = file
                if (promoted && finalPath.isNotBlank() && MotionPhotoConverter.isEnabled(appCtx)) {
                    val converted = runCatching {
                        MotionPhotoConverter.convertReceived(appCtx, listOf(finalPath), "")
                    }.onFailure {
                        Log.w(TAG, "Live Photo conversion failed for $finalPath", it)
                    }.getOrNull()
                    val first = converted?.finalPaths?.firstOrNull()
                    if (!first.isNullOrBlank()) {
                        finalPath = first
                        finalDir = java.io.File(first).parent ?: finalDir
                        finalFile = java.io.File(first).name
                        Log.i(TAG, "Live Photo converted to Motion Photo: $finalPath")
                    }
                }
                var preview = AirDropThumb.load(thumbPath)
                if (preview == null && finalPath.isNotBlank() && AirDropThumb.isImageName(finalPath)) {
                    val tmp = java.io.File(appCtx.cacheDir, "rx-preview.bin")
                    if (AirDropController.copyForPreview(finalPath, tmp)) preview = AirDropThumb.load(tmp.absolutePath, 768)
                    tmp.delete()
                }
                AirDropLiveAlert.showDone(appCtx, sender, finalFile, detail, finalDir, preview, finalPath, thumbPath, promoted)
            } finally {
                pending.finish()
            }
        }
    }

    private fun showIncomingNotification(
        context: Context,
        summary: String,
        thumb: android.graphics.Bitmap? = null,
        count: Int = 0,
        totalBytes: Long = 0L,
    ) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureIncomingChannel(context)

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "POST_NOTIFICATIONS permission not granted; cannot show incoming request popup")
            return
        }

        // Parse "sender" vs "file" from summary like "Thomas's iPhone wants to share photo.jpg"
        // The airdropd summary is typically "<Name> wants to share <file>" or similar.
        val (notifTitle, notifBody) = formatIncomingTitle(summary, count, totalBytes)

        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val acceptIntent = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, AirDropBroadcastReceiver::class.java).setAction(ACTION_ACCEPT_REQUEST),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val declineIntent = PendingIntent.getBroadcast(
            context,
            2,
            Intent(context, AirDropBroadcastReceiver::class.java).setAction(ACTION_DECLINE_REQUEST),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val senderForAvatar = AirDropText.sender(formatIncomingParts(summary).first)
        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setLargeIcon(thumb ?: AirDropAvatar.make(context, senderForAvatar))
            .setColor(AirDropAvatar.ACCENT)
            .setSubText("AirDrop")
            .setContentTitle(notifTitle)
            .setContentText(notifBody.substringBefore('\n'))
            .setStyle(
                if (thumb != null)
                    NotificationCompat.BigPictureStyle().bigPicture(thumb).bigLargeIcon(null as android.graphics.Bitmap?)
                        .setSummaryText(notifBody)
                else NotificationCompat.BigTextStyle().bigText(notifBody)
            )
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(false)
            .setAutoCancel(false)   // keep alive until user acts
            .setContentIntent(openIntent)
            // Decline first (destructive), Accept second (affirmative) — mirrors Apple HIG order
            .addAction(actionNoAuth("Decline", declineIntent))
            .addAction(actionNoAuth("Accept", acceptIntent))
            .build()

        NotificationManagerCompat.from(context).notify(NOTIF_ID, notif)
    }

    /**
     * Parse the airdropd summary string into a heads-up title + body that mirror Apple's style:
     *   Single: Title `iPhone 8`, Body `Wants to share a photo · 2.2 MB\nIMG_2780.jpg`
     *   Multi:  Title `iPhone 8`, Body `Wants to share 3 photos · 10.6 MB\nTrueShot_... and 2 more`
     */
    private fun formatIncomingTitle(summary: String, countExtra: Int = 0, totalBytesExtra: Long = 0L): Pair<String, String> {
        val (rawSender, rawFiles) = formatIncomingParts(summary)
        val who = AirDropText.sender(rawSender)
        // Parse listed items from summary (airdropd lists up to 2 comma-separated items + optional "(+N more)")
        val moreMatch = Regex("\\(\\+(\\d+)\\s+more\\)\\s*$").find(rawFiles)
        val moreCount = moreMatch?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val listedStr = if (moreMatch != null) rawFiles.removeRange(moreMatch.range).trim() else rawFiles
        val items = listedStr.split(Regex(",\\s*(?=[\"\u201c])"))
            .map { AirDropText.file(it) }
            .filter { it.name.isNotBlank() }
        val first = items.firstOrNull() ?: AirDropText.file(rawFiles)
        val totalCount = maxOf(countExtra, items.size + moreCount, 1)
        val distinctKinds = items.map { it.kind }.distinct()
        val effectiveKind = if (distinctKinds.size == 1) distinctKinds[0] else "file"
        val sizeStr = when {
            totalBytesExtra > 0L -> AirDropText.humanSize(totalBytesExtra)
            totalCount == 1 -> first.size
            else -> ""
        }
        val what = AirDropText.countLabel(effectiveKind, totalCount)
        val line = listOf("Wants to share $what", sizeStr)
            .filter { it.isNotBlank() }.joinToString(" \u00b7 ")
        val detail = if (totalCount > 1) "${first.name} and ${totalCount - 1} more" else first.name
        return who to "$line\n$detail"
    }

    /**
     * Returns (sender, fileName) for use in both notification and island overlay.
     */
    private fun formatIncomingParts(summary: String): Pair<String, String> {
        // Try to split on common airdropd patterns:
        //  "Thomas's iPhone wants to share photo.jpg"
        //  "photo.jpg from Thomas's iPhone"
        //  "Incoming from Thomas's iPhone: photo.jpg"
        val wantsTo = Regex("""^(.+?)\s+wants?\s+to\s+(?:share|send):?\s+(.+)$""", RegexOption.IGNORE_CASE)
        val fromColon = Regex("""^[Ii]ncoming\s+from\s+(.+?):\s+(.+)$""")
        val fileFrom = Regex("""^(.+?)\s+from\s+(.+)$""", RegexOption.IGNORE_CASE)

        wantsTo.find(summary)?.let { m ->
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        fromColon.find(summary)?.let { m ->
            return m.groupValues[1].trim() to m.groupValues[2].trim()
        }
        fileFrom.find(summary)?.let { m ->
            // "file from sender"
            return m.groupValues[2].trim() to m.groupValues[1].trim()
        }
        // Fallback
        return "Unknown" to summary
    }
}
