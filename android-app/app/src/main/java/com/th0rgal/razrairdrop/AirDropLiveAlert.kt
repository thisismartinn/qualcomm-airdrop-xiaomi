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
    private const val CHANNEL_ID = "airdrop_live"
    const val NOTIF_ID = 8773
    private const val STALL_TIMEOUT_MS = 30_000L

    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"
    private const val EXTRA_SHORT_CRITICAL_TEXT = "android.shortCriticalText"

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "AirDrop transfers", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Progress of incoming AirDrop transfers"
                setShowBadge(false)
            }
        )
    }

    /** @param progress 0..100, or -1 for indeterminate. */
    fun showProgress(context: Context, sender: String, file: String, progress: Int) {
        if (!canPost(context)) return
        ensureChannel(context)
        val pct = progress.coerceIn(-1, 100)
        val builder = base(context)
            .setContentTitle("Receiving from $sender")
            .setContentText(file)
            .setOngoing(true)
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

    fun showDone(context: Context, sender: String, file: String) {
        if (!canPost(context)) return
        ensureChannel(context)
        val n = base(context)
            .setContentTitle("Received from $sender")
            .setContentText(file)
            .setOngoing(false)
            .setAutoCancel(true)
            .setTimeoutAfter(6000)
            .build()
        NotificationManagerCompat.from(context).notify(NOTIF_ID, n)
    }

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
            .setOnlyAlertOnce(true)
            .setContentIntent(tap)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
    }

    private fun canPost(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
}
