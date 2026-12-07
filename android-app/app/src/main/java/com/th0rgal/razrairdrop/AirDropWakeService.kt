package com.th0rgal.razrairdrop

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service (connectedDevice) that keeps Apple Continuity BLE wake
 * advertising alive while this device is Discoverable, preventing Android 15 /
 * Motorola's app freezer from freezing the process and tearing down BLE.
 */
class AirDropWakeService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private val expireRunnable = Runnable {
        Log.i(TAG, "Discoverable countdown reached 00:00; removing notification")
        AirDropBleWake.stopInternal()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            handler.removeCallbacks(expireRunnable)
            AirDropBleWake.stopInternal()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        instance = this
        ensureChannel()
        val state = AirDropController.readCachedState()
        val untilMs = (state?.everyoneUntil ?: 0L) * 1000L
        val remainingMs = untilMs - System.currentTimeMillis()
        if (untilMs > 0L && remainingMs <= 0L) {
            handler.removeCallbacks(expireRunnable)
            AirDropBleWake.stopInternal()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val notification = buildNotification(this, state)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIF_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(NOTIF_ID, notification)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to enter foreground", e)
            stopSelf()
            return START_NOT_STICKY
        }

        scheduleExpiry(untilMs)
        val lowPower = intent?.getBooleanExtra(EXTRA_LOW_POWER, true) ?: true
        AirDropBleWake.startInternal(applicationContext, lowPower)
        return START_STICKY
    }

    private fun scheduleExpiry(untilMs: Long) {
        handler.removeCallbacks(expireRunnable)
        if (untilMs > 0L) {
            val delayMs = (untilMs - System.currentTimeMillis()).coerceAtLeast(0L)
            handler.postDelayed(expireRunnable, delayMs)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(expireRunnable)
        if (instance === this) instance = null
        AirDropBleWake.stopInternal()
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "AirDrop Discoverable",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Keeps Apple AirDrop BLE wake active while discoverable"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    companion object {
        private const val TAG = "AirDropWakeService"
        private const val CHANNEL_ID = "airdrop_discoverable"
        private const val NOTIF_ID = 4201
        private const val ACTION_STOP = "com.th0rgal.razrairdrop.WAKE_STOP"
        private const val EXTRA_LOW_POWER = "low_power"

        @Volatile
        private var instance: AirDropWakeService? = null

        /** Re-post the ongoing notification with fresh status text / countdown. */
        fun refresh(context: Context) {
            val appCtx = context.applicationContext
            val nm = appCtx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.activeNotifications.none { it.id == NOTIF_ID }) return
            val state = AirDropController.readCachedState()
            val untilMs = (state?.everyoneUntil ?: 0L) * 1000L
            if (untilMs > 0L && untilMs <= System.currentTimeMillis()) {
                sync(appCtx, active = false, lowPower = true)
                return
            }
            instance?.scheduleExpiry(untilMs)
            runCatching { nm.notify(NOTIF_ID, buildNotification(appCtx, state)) }
        }

        private fun buildNotification(ctx: Context, state: AirDropState? = AirDropController.readCachedState()): Notification {
            val openIntent = PendingIntent.getActivity(
                ctx, 0,
                Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            fun act(title: String, action: String, code: Int) = NotificationCompat.Action.Builder(
                0, title,
                PendingIntent.getBroadcast(
                    ctx, code,
                    Intent(ctx, AirDropBroadcastReceiver::class.java).setAction(action),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            ).setAuthenticationRequired(false).build()
            val b = NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_qs_airdrop)
                .setContentTitle("AirDrop")
                .setContentText(state?.statusLine() ?: "AirDrop is on")
                .setOngoing(true)
                .setSilent(true)
                .setContentIntent(openIntent)
                .addAction(act("Turn off", AirDropBroadcastReceiver.ACTION_TURN_OFF, 11))
            val untilMs = (state?.everyoneUntil ?: 0L) * 1000L
            if (untilMs > System.currentTimeMillis()) {
                b.setWhen(untilMs).setShowWhen(true)
                    .setUsesChronometer(true).setChronometerCountDown(true)
                    .addAction(act("Extend 10 min", AirDropBroadcastReceiver.ACTION_EXTEND, 12))
            }
            return b.build()
        }

        fun sync(context: Context, active: Boolean, lowPower: Boolean) {
            val appCtx = context.applicationContext
            if (active) {
                val intent = Intent(appCtx, AirDropWakeService::class.java)
                    .putExtra(EXTRA_LOW_POWER, lowPower)
                runCatching {
                    ContextCompat.startForegroundService(appCtx, intent)
                }.onFailure { e ->
                    Log.w(TAG, "startForegroundService failed; falling back to direct BLE", e)
                    AirDropBleWake.startInternal(appCtx, lowPower)
                }
            } else {
                val intent = Intent(appCtx, AirDropWakeService::class.java).setAction(ACTION_STOP)
                runCatching { appCtx.stopService(intent) }
                runCatching { appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) }
                AirDropBleWake.stopInternal()
            }
        }
    }
}
