package com.th0rgal.razrairdrop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

/**
 * Foreground service (connectedDevice type) that runs the actual AirDrop transfer
 * so the user can close ShareActivity immediately after tapping a peer.
 *
 * Start via [AirDropTransferService.startSend] / [AirDropTransferService.startSendUrl].
 * The service handles staging-dir cleanup when the transfer finishes.
 */
class AirDropTransferService : Service() {

    companion object {
        private const val CHANNEL_ID = "airdrop_send_v2"
        private const val NOTIF_ID = 8772
        private const val RESULT_NOTIF_ID = 8774
        private const val ACTION_CANCEL = "com.th0rgal.razrairdrop.ACTION_CANCEL_SEND"
        private const val RESULT_TIMEOUT_MS = 15_000L

        /** True while a send is in flight (used by the notification janitor). */
        @Volatile
        var isRunning: Boolean = false
            private set

        /** Remove any leftover AirDrop notifications when nothing is actually running. */
        fun sweepStale(context: Context) {
            if (isRunning) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val pendingIncoming = AirDropController.readCachedState()?.pendingRequest?.isNotBlank() == true
            listOf(8771, NOTIF_ID, 8773, RESULT_NOTIF_ID).forEach { id ->
                if (id == 8771 && pendingIncoming) return@forEach
                runCatching { nm.cancel(id) }
            }
        }

        private const val EXTRA_PEER_ID = "peer_id"
        private const val EXTRA_PEER_NAME = "peer_name"
        private const val EXTRA_PEER_MAC = "peer_mac"
        private const val EXTRA_PEER_RSSI = "peer_rssi"
        private const val EXTRA_PEER_VIA_AIRDROP = "peer_via_airdrop"
        private const val EXTRA_PEER_KIND = "peer_kind"
        private const val EXTRA_FILE_PATHS = "file_paths"
        private const val EXTRA_URL = "url"
        private const val EXTRA_STAGING_DIR = "staging_dir"
        private const val EXTRA_THUMB = "thumb_path"
        private const val EXTRA_CONVERT_MOTION_PHOTOS = "convert_motion_photos"

        fun startSend(
            context: Context,
            peer: AirDropPeer,
            filePaths: List<String>,
            stagingDir: File?,
            thumbPath: String? = null,
            convertMotionPhotos: Boolean? = null,
        ) {
            val intent = buildBaseIntent(context, peer, stagingDir).apply {
                thumbPath?.let { putExtra(EXTRA_THUMB, it) }
                convertMotionPhotos?.let { putExtra(EXTRA_CONVERT_MOTION_PHOTOS, it) }
                putStringArrayListExtra(EXTRA_FILE_PATHS, ArrayList(filePaths))
            }
            context.startForegroundService(intent)
        }

        fun startSendUrl(
            context: Context,
            peer: AirDropPeer,
            url: String,
            stagingDir: File?,
            thumbPath: String? = null,
        ) {
            val intent = buildBaseIntent(context, peer, stagingDir).apply {
                thumbPath?.let { putExtra(EXTRA_THUMB, it) }
                putExtra(EXTRA_URL, url)
            }
            context.startForegroundService(intent)
        }

        private fun buildBaseIntent(context: Context, peer: AirDropPeer, stagingDir: File?) =
            Intent(context, AirDropTransferService::class.java).apply {
                putExtra(EXTRA_PEER_ID, peer.id)
                putExtra(EXTRA_PEER_NAME, peer.name)
                putExtra(EXTRA_PEER_MAC, peer.mac)
                peer.rssi?.let { putExtra(EXTRA_PEER_RSSI, it) }
                putExtra(EXTRA_PEER_VIA_AIRDROP, peer.discoveredViaAirDrop)
                putExtra(EXTRA_PEER_KIND, peer.kind.name)
                stagingDir?.absolutePath?.let { putExtra(EXTRA_STAGING_DIR, it) }
            }
    }

    @Volatile
    private var cancelled = false
    private var largeIcon: android.graphics.Bitmap? = null
    private var sendTitle = "AirDrop"
    private var sendDetail = ""
    private var sendPct = -1
    private var sendStats = ""
    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + job)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent.action == ACTION_CANCEL) {
            cancelled = true
            scope.launch { AirDropController.cancelSend() }
            return START_NOT_STICKY
        }
        isRunning = true
        cancelled = false
        sendPct = -1
        sendStats = ""

        val peerId = intent.getStringExtra(EXTRA_PEER_ID) ?: ""
        val peerName = intent.getStringExtra(EXTRA_PEER_NAME) ?: ""
        val peerMac = intent.getStringExtra(EXTRA_PEER_MAC)
        val peerRssi = if (intent.hasExtra(EXTRA_PEER_RSSI)) intent.getIntExtra(EXTRA_PEER_RSSI, 0) else null
        val peerViaAirDrop = intent.getBooleanExtra(EXTRA_PEER_VIA_AIRDROP, false)
        val peerKind = runCatching {
            DeviceKind.valueOf(intent.getStringExtra(EXTRA_PEER_KIND) ?: "OTHER")
        }.getOrDefault(DeviceKind.OTHER)
        val stagingDirPath = intent.getStringExtra(EXTRA_STAGING_DIR)
        val stagingDir = stagingDirPath?.let { File(it) }

        val peer = AirDropPeer(
            id = peerId,
            name = peerName,
            mac = peerMac,
            rssi = peerRssi,
            discoveredViaAirDrop = peerViaAirDrop,
            kind = peerKind,
        )

        val filePaths = intent.getStringArrayListExtra(EXTRA_FILE_PATHS)
        val url = intent.getStringExtra(EXTRA_URL)

        val displayName = peerName.ifBlank { peerMac ?: peerId }
        largeIcon = intent.getStringExtra(EXTRA_THUMB)
            ?.let { runCatching { android.graphics.BitmapFactory.decodeFile(it) }.getOrNull() }
            ?: AirDropAvatar.make(this, displayName)
        sendTitle = "Sending to $displayName"
        sendDetail = when {
            filePaths != null && filePaths.size == 1 -> File(filePaths[0]).name
            filePaths != null -> "${filePaths.size} files"
            url != null -> url
            else -> ""
        }
        startFg(sendDetail.ifBlank { "Sending\u2026" })

        val poller = scope.launch {
            // Real progress: airdropctl reports the step ("preparing", "finding", "waiting", "sending")
            // and, once data flows, owly's byte count capped at what the peer acknowledged. Polled
            // every 500 ms starting immediately so quick sends still show each step.
            var lastBytes = 0L
            var lastAt = 0L
            var rate = 0.0
            var best = 0L
            fun post() = runCatching {
                NotificationManagerCompat.from(this@AirDropTransferService)
                    .notify(NOTIF_ID, buildProgressNotif(sendDetail.ifBlank { "Sending\u2026" }, ongoing = true))
            }
            while (true) {
                val p = AirDropController.sendProgress()
                if (p != null) {
                    if (p.total > 0L && p.stage == "sending") {
                        val sent = maxOf(best, p.sent.coerceAtMost(p.total))
                        best = sent
                        val now = System.currentTimeMillis()
                        if (lastAt == 0L) { lastAt = now; lastBytes = sent }
                        else if (now - lastAt >= 2000) {
                            val inst = (sent - lastBytes) * 1000.0 / (now - lastAt)
                            rate = if (rate == 0.0) inst else rate * 0.75 + inst * 0.25
                            lastAt = now; lastBytes = sent
                        }
                        val pct = (sent * 100 / p.total).toInt().coerceIn(if (sent > 0) 1 else 0, 99)
                        val tail = if (rate >= 1024) {
                            " \u00b7 ${AirDropText.rate(rate.toLong())} \u00b7 ${AirDropText.eta(((p.total - sent) / rate).toLong())} left"
                        } else ""
                        val stats = "$pct% \u00b7 " + AirDropText.progressDetail(
                            "${AirDropText.humanSize(sent)} / ${AirDropText.humanSize(p.total)}"
                        ) + tail
                        if (pct != sendPct || stats != sendStats) {
                            sendPct = pct; sendStats = stats; post()
                        }
                    } else {
                        val label = when (p.stage) {
                            "preparing" -> "Preparing\u2026"
                            "finding" -> "Finding $displayName\u2026"
                            "waiting" -> "Waiting for $displayName to accept"
                            "sending" -> "Sending\u2026"
                            else -> ""
                        }
                        if (label.isNotBlank() && label != sendStats) {
                            sendPct = -1; sendStats = label; post()
                        }
                    }
                }
                delay(500)
            }
        }
        val convertOverride: Boolean? = if (intent.hasExtra(EXTRA_CONVERT_MOTION_PHOTOS)) {
            intent.getBooleanExtra(EXTRA_CONVERT_MOTION_PHOTOS, true)
        } else {
            null
        }
        scope.launch {
            var liveTempDir: File? = null
            val result = try {
                when {
                    filePaths != null -> {
                        val prep = LivePhotoEncoder.prepareOutgoingPaths(
                            this@AirDropTransferService,
                            filePaths,
                            convertOverride,
                        )
                        liveTempDir = prep.tempDir
                        AirDropController.sendFiles(peer, prep.paths, intent.getStringExtra(EXTRA_THUMB))
                    }
                    url != null -> AirDropController.sendUrl(peer, url)
                    else -> SendResult(false, "No payload")
                }
            } finally {
                runCatching { liveTempDir?.deleteRecursively() }
            }

            poller.cancel()
            // Report the outcome the moment the transfer ends; housekeeping comes after.
            isRunning = false
            finishWithResult(displayName, result)
            runCatching { stagingDir?.deleteRecursively() }
            runCatching { AirDropController.releaseRadio() }
            stopSelf(startId)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
        scope.cancel()
        job.cancel()
    }

    // ── Notification helpers ──────────────────────────────────────────────────

    private fun ensureChannel() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "AirDrop sending",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Live transfer progress for outgoing AirDrop sends"
            setShowBadge(false)
        }
        nm.createNotificationChannel(ch)
    }

    private fun startFg(contentText: String) {
        val notif = buildProgressNotif(contentText, ongoing = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    /**
     * Drop the foreground notification for good and, unless the user cancelled,
     * post a separate self-dismissing result notification. Using a different id
     * and stopForeground() avoids the "stuck, can't swipe away" state.
     */
    private fun finishWithResult(displayName: String, result: SendResult) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        stopForeground(STOP_FOREGROUND_REMOVE)
        runCatching { nm.cancel(NOTIF_ID) }
        if (cancelled || result.message.contains("Cancelled", ignoreCase = true)) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) return
        val text = if (result.ok) "Sent to $displayName" else "Failed: ${result.message.take(80)}"
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setLargeIcon(largeIcon)
            .setColor(AirDropAvatar.ACCENT)
            .setSubText("AirDrop")
            .setContentTitle(if (result.ok) "Sent" else "Couldn\u2019t send")
            .setContentText(if (result.ok) "$sendDetail \u00b7 to $displayName" else text)
            .setAutoCancel(true)
            .setOngoing(false)
            .setTimeoutAfter(RESULT_TIMEOUT_MS)
            .setContentIntent(tapIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        NotificationManagerCompat.from(this).notify(RESULT_NOTIF_ID, notif)
    }

    private fun buildProgressNotif(contentText: String, ongoing: Boolean): Notification {
        val tapIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setLargeIcon(largeIcon)
            .setColor(AirDropAvatar.ACCENT)
            .setSubText(if (ongoing && sendStats.isNotBlank()) "AirDrop \u00b7 $sendStats" else "AirDrop")
            .setContentTitle(if (ongoing) sendTitle else "AirDrop")
            .setContentText(contentText)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setProgress(100, sendPct.coerceAtLeast(0), ongoing && sendPct < 0)  // indeterminate until the first byte count
            .setContentIntent(tapIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (ongoing) {
            val cancelIntent = PendingIntent.getService(
                this, 4,
                Intent(this, AirDropTransferService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                NotificationCompat.Action.Builder(0, "Cancel", cancelIntent).setAuthenticationRequired(false).build()
            )
        }
        // Android 16+: ask for a Live Update (status-bar chip) while the send is in flight.
        if (ongoing) AirDropLiveAlert.promote(builder, if (sendPct >= 0) "$sendPct%" else "Sending")
        return builder.build()
    }
}
