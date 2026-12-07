package com.th0rgal.razrairdrop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Hardware-filtered inbound BLE scanner for Apple Continuity AirDrop beacons
 * (Company ID 0x004C, Type 0x05). Hosted in [AirDropBleMonitorService] (a
 * connectedDevice foreground service with a silent IMPORTANCE_MIN notification)
 * so HyperOS / Android app freezer cannot suppress BLE callbacks when the app
 * is swiped away or the screen is off.
 */
object AirDropBleScanner {
    private const val TAG = "AirDropBleScanner"
    private const val PREFS_NAME = "airdrop_ble_wake"
    private const val KEY_ENABLED = "inbound_ble_wake"
    private const val APPLE_COMPANY_ID = 0x004C
    private const val REQ_SCAN_MATCH = 8779
    private const val REQ_ENABLE = 8780
    private const val REQ_DISMISS = 8781
    private const val NOTIF_ID = 8782
    private const val CHANNEL_ID = "airdrop_ble_prompt"
    private const val COOLDOWN_MS = 45_000L
    private const val PROMPT_TIMEOUT_MS = 30_000L
    private const val MIN_RSSI_DBM = -75

    const val ACTION_BLE_WAKE_MATCH = "com.th0rgal.razrairdrop.ACTION_BLE_WAKE_MATCH"
    const val ACTION_BLE_WAKE_ENABLE = "com.th0rgal.razrairdrop.ACTION_BLE_WAKE_ENABLE"
    const val ACTION_BLE_WAKE_DISMISS = "com.th0rgal.razrairdrop.ACTION_BLE_WAKE_DISMISS"

    private val lock = Any()
    private var scanRegistered = false

    @Volatile
    private var lastWakeElapsedMs: Long = 0L

    fun isEnabled(context: Context): Boolean =
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        val appCtx = context.applicationContext
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        if (!enabled) dismissPrompt(appCtx)
        return sync(appCtx)
    }

    fun hasPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun sync(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (!isEnabled(appCtx)) {
            AirDropBleMonitorService.stop(appCtx)
            return false
        }
        if (!hasPermission(appCtx)) {
            Log.w(TAG, "BLUETOOTH_SCAN not granted; skipping BLE monitor service")
            return false
        }
        val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        if (btManager?.adapter?.isEnabled != true) {
            Log.w(TAG, "Bluetooth disabled; BLE monitor will start when BT turns on")
            return false
        }
        return AirDropBleMonitorService.start(appCtx)
    }

    private fun scanPendingIntent(appCtx: Context): PendingIntent {
        val intent = Intent(appCtx, AirDropBleScanReceiver::class.java).setAction(ACTION_BLE_WAKE_MATCH)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(appCtx, REQ_SCAN_MATCH, intent, flags)
    }

    @Suppress("MissingPermission")
    internal fun startScanInternal(context: Context): Boolean = synchronized(lock) {
        val appCtx = context.applicationContext
        if (!hasPermission(appCtx)) return false
        val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) return false
        val scanner = adapter.bluetoothLeScanner ?: return false

        val filter = ScanFilter.Builder()
            .setManufacturerData(
                APPLE_COMPANY_ID,
                byteArrayOf(0x05),
                byteArrayOf(0xFF.toByte()),
            )
            .build()

        // PendingIntent scan is exempt from Android's ScanCallback background/30-min opportunistic
        // downgrade, while AirDropBleMonitorService keeps HyperOS from freezing PendingIntent delivery.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setNumOfMatches(ScanSettings.MATCH_NUM_ONE_ADVERTISEMENT)
            .build()

        val pi = scanPendingIntent(appCtx)
        return runCatching {
            if (scanRegistered) {
                runCatching { scanner.stopScan(pi) }
            }
            val rc = scanner.startScan(listOf(filter), settings, pi)
            if (rc == 0) {
                scanRegistered = true
                Log.i(TAG, "PendingIntent BLE AirDrop prompt scan started (BALANCED, 0x004C/0x05)")
                true
            } else {
                scanRegistered = false
                Log.w(TAG, "PendingIntent BLE scan start failed: rc=$rc")
                false
            }
        }.getOrElse { e ->
            scanRegistered = false
            Log.w(TAG, "Failed to start PendingIntent BLE scan", e)
            false
        }
    }

    @Suppress("MissingPermission")
    internal fun stopScanInternal(context: Context) {
        synchronized(lock) {
            val appCtx = context.applicationContext
            scanRegistered = false
            val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val scanner = btManager?.adapter?.bluetoothLeScanner ?: return
            runCatching {
                scanner.stopScan(scanPendingIntent(appCtx))
                Log.i(TAG, "PendingIntent BLE AirDrop prompt scan stopped")
            }
        }
    }

    internal fun handleScanResults(appCtx: Context, results: List<ScanResult>) {
        if (!isEnabled(appCtx)) return
        if (!shouldTriggerWake(results)) return
        val cached = AirDropController.readCachedState()
        if (cached?.discoverable == true) return
        Log.i(TAG, "Nearby Apple AirDrop BLE beacon detected; posting prompt notification")
        showPrompt(appCtx)
    }

    private fun ensurePromptChannel(appCtx: Context) {
        val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Nearby AirDrop prompts",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Asks whether to enable AirDrop when a nearby Apple device opens Share"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
    }

    @Suppress("MissingPermission")
    internal fun showPrompt(context: Context) {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "POST_NOTIFICATIONS not granted; cannot show BLE AirDrop prompt")
            return
        }
        ensurePromptChannel(appCtx)

        val enablePi = PendingIntent.getBroadcast(
            appCtx,
            REQ_ENABLE,
            Intent(appCtx, AirDropBleScanReceiver::class.java).setAction(ACTION_BLE_WAKE_ENABLE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismissPi = PendingIntent.getBroadcast(
            appCtx,
            REQ_DISMISS,
            Intent(appCtx, AirDropBleScanReceiver::class.java).setAction(ACTION_BLE_WAKE_DISMISS),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val body = "Someone nearby may want to share with you. Enable AirDrop for 90 s? (Wi-Fi may pause briefly.)"
        val notif = NotificationCompat.Builder(appCtx, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setColor(AirDropAvatar.ACCENT)
            .setContentTitle("Enable AirDrop?")
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .setTimeoutAfter(PROMPT_TIMEOUT_MS)
            .setContentIntent(enablePi)
            .addAction(0, "Enable (90 s)", enablePi)
            .addAction(0, "Not now", dismissPi)
            .build()

        NotificationManagerCompat.from(appCtx).notify(NOTIF_ID, notif)
    }

    internal fun dismissPrompt(context: Context) {
        NotificationManagerCompat.from(context.applicationContext).cancel(NOTIF_ID)
    }

    internal fun shouldTriggerWake(results: List<ScanResult>?): Boolean {
        if (results.isNullOrEmpty()) return false
        val strongEnough = results.any { it.rssi >= MIN_RSSI_DBM }
        if (!strongEnough) return false
        val now = SystemClock.elapsedRealtime()
        if (now - lastWakeElapsedMs < COOLDOWN_MS) return false
        lastWakeElapsedMs = now
        return true
    }
}

/**
 * Lightweight connectedDevice foreground service keeping the hardware-filtered
 * BLE AirDrop listener alive when the app is closed on HyperOS / Android 16.
 */
class AirDropBleMonitorService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !AirDropBleScanner.isEnabled(applicationContext)) {
            AirDropBleScanner.stopScanInternal(applicationContext)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        val notification = buildNotification()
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
            Log.w(TAG, "Failed to start BLE monitor foreground service", e)
            stopSelf()
            return START_NOT_STICKY
        }

        AirDropBleScanner.startScanInternal(applicationContext)
        return START_STICKY
    }

    override fun onDestroy() {
        AirDropBleScanner.stopScanInternal(applicationContext)
        super.onDestroy()
    }

    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Nearby AirDrop listener",
                    NotificationManager.IMPORTANCE_MIN,
                ).apply {
                    description = "Silent background listener for nearby Apple AirDrop beacons"
                    setShowBadge(false)
                },
            )
        }
    }

    private fun buildNotification(): Notification {
        val openPi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_airdrop)
            .setContentTitle("AirDrop")
            .setContentText("Listening for nearby Apple AirDrop")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPi)
            .build()
    }

    companion object {
        private const val TAG = "AirDropBleMonitor"
        private const val CHANNEL_ID = "airdrop_ble_monitor"
        private const val NOTIF_ID = 4202
        private const val ACTION_STOP = "com.th0rgal.razrairdrop.BLE_MONITOR_STOP"

        fun start(context: Context): Boolean {
            val appCtx = context.applicationContext
            return runCatching {
                ContextCompat.startForegroundService(
                    appCtx,
                    Intent(appCtx, AirDropBleMonitorService::class.java),
                )
                true
            }.getOrElse { e ->
                Log.w(TAG, "startForegroundService failed", e)
                false
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            AirDropBleScanner.stopScanInternal(appCtx)
            runCatching {
                appCtx.stopService(Intent(appCtx, AirDropBleMonitorService::class.java))
            }
        }
    }
}

class AirDropBleScanReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        when (intent.action) {
            AirDropBleScanner.ACTION_BLE_WAKE_MATCH -> {
                val results: List<ScanResult> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(
                        BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
                        ScanResult::class.java,
                    )
                } else {
                    intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
                } ?: emptyList()
                AirDropBleScanner.handleScanResults(appCtx, results)
            }
            Intent.ACTION_BOOT_COMPLETED -> {
                AirDropBleScanner.sync(appCtx)
            }
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (st == BluetoothAdapter.STATE_ON) {
                    AirDropBleScanner.sync(appCtx)
                } else if (st == BluetoothAdapter.STATE_OFF) {
                    AirDropBleMonitorService.stop(appCtx)
                }
            }
            AirDropBleScanner.ACTION_BLE_WAKE_DISMISS -> {
                AirDropBleScanner.dismissPrompt(appCtx)
            }
            AirDropBleScanner.ACTION_BLE_WAKE_ENABLE -> {
                AirDropBleScanner.dismissPrompt(appCtx)
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        Log.i("AirDropBleScanner", "User confirmed BLE prompt; enabling AirDrop for 90 s")
                        val state = AirDropController.everyoneSeconds(90, appCtx)
                        AirDropBleWake.setDiscoverableActive(appCtx, state.discoverable)
                        AirDropController.requestTileSync(appCtx)
                    } catch (e: Exception) {
                        Log.w("AirDropBleScanner", "Failed to enable AirDrop from BLE prompt", e)
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
