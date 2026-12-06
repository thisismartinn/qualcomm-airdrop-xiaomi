package com.th0rgal.razrairdrop

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

/**
 * Receive/transfer progress as a standard ongoing notification that asks Android 16+ to promote it
 * to a Live Update (status-bar chip + lock-screen). On older versions, or if the user turns Live
 * Updates off for the app, it is just an ordinary progress notification.
 *
 * The promotion keys are set through extras so this compiles against SDK 35:
 *   Notification.EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
 *   Notification.EXTRA_SHORT_CRITICAL_TEXT      = "android.shortCriticalText"
 * (needs POST_PROMOTED_NOTIFICATIONS; the notification must be ongoing, use a standard style, no
 * custom views and not be colorized).
 */
object AirDropLiveAlert {
    // v2 channels: Android never raises the importance of an existing channel, and the old
    // one was DEFAULT (no heads-up). HIGH lets the first post pop up; updates stay silent.
    private const val CHANNEL_ID = "airdrop_live_v2"
    private const val RECEIVED_CHANNEL_ID = "airdrop_received"
    const val RECEIVED_NOTIF_ID = 8775
    const val NOTIF_ID = 8773
    private const val STALL_TIMEOUT_MS = 30_000L

    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AirDrop receiving", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Live progress while receiving an AirDrop transfer"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(RECEIVED_CHANNEL_ID, "AirDrop received", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Confirmation with the save location when files arrive"
            }
        )
    }

    /** @param progress 0..100, or -1 for indeterminate. */
    fun showProgress(context: Context, sender: String, file: String, progress: Int, detail: String = "", thumb: android.graphics.Bitmap? = null) {
        if (!canPost(context)) return
        ensureChannel(context)
        val pct = progress.coerceIn(-1, 100)
        val who = AirDropText.sender(sender)
        val info = AirDropText.file(file)
        val stats = buildList {
            if (pct >= 0) add("$pct%")
            AirDropText.progressDetail(detail).takeIf { it.isNotBlank() }?.let { add(it) }
        }.joinToString(" \u00b7 ")
        val builder = base(context)
            .setLargeIcon(thumb ?: AirDropAvatar.make(context, who))
            .setContentTitle(who)
            .setContentText("Receiving ${info.name}")
            .setSubText(if (stats.isBlank()) "AirDrop" else "AirDrop \u00b7 $stats")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            // Safety net: a stalled transfer must never leave this stuck. Every progress update
            // re-posts the notification and so refreshes the timeout.
            .setTimeoutAfter(STALL_TIMEOUT_MS)
            .setProgress(100, pct.coerceAtLeast(0), pct < 0)
            .addAction(
                0, "Dismiss",
                PendingIntent.getBroadcast(
                    context, 3,
                    Intent(context, AirDropBroadcastReceiver::class.java)
                        .setAction(AirDropBroadcastReceiver.ACTION_DISMISS_LIVE),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
        builder.addExtras(
            Bundle().apply {
                putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                // Short text shown in the status-bar chip (keep it very short).
                putString(EXTRA_SHORT_CRITICAL_TEXT, if (pct >= 0) "$pct%" else "AirDrop")
            }
        )
        NotificationManagerCompat.from(context).notify(NOTIF_ID, builder.build())
    }

    /**
     * Completion notice. It first appears as a Live Update (status-bar chip / island) with quick
     * actions - Open, Share, Dismiss - then, after [PROMOTED_DONE_MS], is quietly re-posted as an
     * ordinary persistent notification so it does not hog the chip. Tapping it opens the folder.
     */
    fun showDone(
        context: Context, sender: String, file: String, extra: String = "", dir: String = "",
        preview: android.graphics.Bitmap? = null, savedPath: String = "", thumbPath: String = "",
        promoted: Boolean = true,
    ) {
        if (!canPost(context)) return
        ensureChannel(context)
        val shownDir = AirDropFolders.friendly(dir.ifBlank { "/sdcard/Download/AirDrop" })
        val who = AirDropText.sender(sender)
        val info = AirDropText.file(file)
        val extraCount = Regex("\\+(\\d+)\\s+more").find(extra)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val totalCount = if (extraCount > 0) extraCount + 1 else 1
        val title = if (totalCount > 1) {
            "${AirDropText.countLabel(info.kind, totalCount)} received"
        } else {
            "${info.name} received"
        }
        val firstLine = buildList {
            add("From $who")
            if (totalCount > 1) add("${info.name} and $extraCount more")
            else if (info.size.isNotBlank()) add(info.size)
        }.joinToString(" \u00b7 ")
        val folderIntent = AirDropFolders.openPendingIntent(context, dir, 21)
        val b = NotificationCompat.Builder(context, RECEIVED_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setLargeIcon(preview ?: AirDropAvatar.make(context, who))
            .setColor(AirDropAvatar.ACCENT)
            .setSubText("AirDrop")
            .setContentTitle(title)
            .setContentText("$firstLine \u00b7 Saved to $shownDir")
            .setStyle(
                if (preview != null)
                    NotificationCompat.BigPictureStyle().bigPicture(preview).bigLargeIcon(null as android.graphics.Bitmap?)
                        .setSummaryText("$firstLine \u00b7 Saved to $shownDir")
                else NotificationCompat.BigTextStyle().bigText("$firstLine\nSaved to $shownDir")
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(folderIntent)
        if (savedPath.isNotBlank()) {
            b.addAction(0, "Open", fileAction(context, AirDropBroadcastReceiver.ACTION_OPEN_SAVED, 31, savedPath))
            b.addAction(0, "Share", fileAction(context, AirDropBroadcastReceiver.ACTION_SHARE_SAVED, 32, savedPath))
        } else {
            b.addAction(NotificationCompat.Action.Builder(0, "Open folder", folderIntent).setAuthenticationRequired(true).build())
        }
        if (promoted) {
            b.setOngoing(true).setAutoCancel(false)
            b.addAction(
                0, "Dismiss",
                PendingIntent.getBroadcast(
                    context, 33,
                    Intent(context, AirDropBroadcastReceiver::class.java)
                        .setAction(AirDropBroadcastReceiver.ACTION_DISMISS_DONE),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            )
            promote(b, "Saved")
            b.setDefaults(NotificationCompat.DEFAULT_ALL)
        } else {
            // Demoted copy: keep it around quietly, no sound, no chip.
            b.setOngoing(false).setAutoCancel(true).setOnlyAlertOnce(true).setSilent(true)
        }
        // The progress notification is replaced by this one.
        NotificationManagerCompat.from(context).cancel(NOTIF_ID)
        NotificationManagerCompat.from(context).notify(RECEIVED_NOTIF_ID, b.build())
        if (promoted) {
            context.getSharedPreferences("ui_prefs", Context.MODE_PRIVATE).edit()
                .putString("last_received", "$sender|$file|$extra|$dir|${System.currentTimeMillis()}")
                .apply()
            scheduleDemote(context, sender, file, extra, dir, savedPath, thumbPath)
        }
    }

    private const val PROMOTED_DONE_MS = 20_000L

    private fun fileAction(context: Context, action: String, code: Int, path: String): PendingIntent =
        PendingIntent.getBroadcast(
            context, code,
            Intent(context, AirDropBroadcastReceiver::class.java).setAction(action).putExtra("path", path),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    private fun scheduleDemote(
        context: Context, sender: String, file: String, extra: String, dir: String, path: String, thumb: String,
    ) {
        val pi = PendingIntent.getBroadcast(
            context, 34,
            Intent(context, AirDropBroadcastReceiver::class.java)
                .setAction(AirDropBroadcastReceiver.ACTION_DEMOTE_DONE)
                .putExtra("sender", sender).putExtra("file", file).putExtra("detail", extra)
                .putExtra("dir", dir).putExtra("path", path).putExtra("thumb", thumb),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        runCatching {
            context.getSystemService(android.app.AlarmManager::class.java)
                .set(android.app.AlarmManager.RTC, System.currentTimeMillis() + PROMOTED_DONE_MS, pi)
        }
    }

    fun hideDone(context: Context) {
        NotificationManagerCompat.from(context).cancel(RECEIVED_NOTIF_ID)
    }

    /** True while the completion notice is still on screen (so a late demote does not resurrect a dismissed one). */
    fun doneStillShown(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java).activeNotifications.any { it.id == RECEIVED_NOTIF_ID }

    fun hide(context: Context) {
        NotificationManagerCompat.from(context).cancel(NOTIF_ID)
    }

    /** Applies the Live Update request to an existing (ongoing) notification builder. */
    fun promote(builder: NotificationCompat.Builder, shortText: String): NotificationCompat.Builder =
        builder.addExtras(
            Bundle().apply {
                putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)
                putString(EXTRA_SHORT_CRITICAL_TEXT, shortText)
            }
        )

    private fun base(context: Context): NotificationCompat.Builder {
        val tap = PendingIntent.getActivity(
            context, 0,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setColor(AirDropAvatar.ACCENT)
            .setSubText("AirDrop")
            .setOnlyAlertOnce(true)
            .setContentIntent(tap)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    }

    private fun canPost(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
}
