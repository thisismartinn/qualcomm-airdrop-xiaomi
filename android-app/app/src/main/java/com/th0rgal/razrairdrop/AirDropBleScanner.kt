package com.th0rgal.razrairdrop

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Hardware-offloaded inbound BLE scanner for Apple Continuity AirDrop beacons
 * (Company ID 0x004C, Type 0x05). When an iPhone/iPad/Mac opens its Share sheet
 * nearby, posts a concise prompt asking whether to enable AirDrop for 90 s
 * (warning that Wi-Fi may pause briefly) instead of toggling the radio silently.
 */
object AirDropBleScanner {
    private const val TAG = "AirDropBleScanner"
    private const val PREFS_NAME = "airdrop_ble_wake"
    private const val KEY_ENABLED = "inbound_ble_wake"
    private const val APPLE_COMPANY_ID = 0x004C
    private const val REQ_CODE = 8779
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
        return if (isEnabled(appCtx)) start(appCtx) else {
            stop(appCtx)
            false
        }
    }

    private fun pendingIntent(appCtx: Context): PendingIntent {
        val intent = Intent(appCtx, AirDropBleScanReceiver::class.java).apply {
            action = ACTION_BLE_WAKE_MATCH
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getBroadcast(appCtx, REQ_CODE, intent, flags)
    }

    @Suppress("MissingPermission")
    fun start(context: Context): Boolean {
        val appCtx = context.applicationContext
        if (!hasPermission(appCtx)) {
            Log.w(TAG, "BLUETOOTH_SCAN not granted; skipping inbound BLE prompt")
            return false
        }
        val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "Bluetooth disabled; inbound BLE prompt will arm when BT turns on")
            return false
        }
        val scanner = adapter.bluetoothLeScanner ?: run {
            Log.w(TAG, "BluetoothLeScanner unavailable")
            return false
        }

        val filter = ScanFilter.Builder()
            .setManufacturerData(
                APPLE_COMPANY_ID,
                byteArrayOf(0x05),
                byteArrayOf(0xFF.toByte()),
            )
            .build()

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .build()

        return runCatching {
            val rc = scanner.startScan(listOf(filter), settings, pendingIntent(appCtx))
            if (rc == 0) {
                Log.i(TAG, "Inbound BLE AirDrop prompt armed (hardware-filtered 0x004C/0x05)")
                true
            } else {
                Log.w(TAG, "startScan(PendingIntent) returned error code $rc")
                false
            }
        }.getOrElse { e ->
            Log.w(TAG, "Failed to arm inbound BLE prompt", e)
            false
        }
    }

    @Suppress("MissingPermission")
    fun stop(context: Context) {
        val appCtx = context.applicationContext
        if (!hasPermission(appCtx)) return
        val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = btManager?.adapter?.bluetoothLeScanner ?: return
        runCatching {
            scanner.stopScan(pendingIntent(appCtx))
            Log.i(TAG, "Inbound BLE AirDrop prompt disarmed")
        }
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

class AirDropBleScanReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val appCtx = context.applicationContext
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                AirDropBleScanner.sync(appCtx)
            }
            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val st = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                if (st == BluetoothAdapter.STATE_ON) {
                    AirDropBleScanner.sync(appCtx)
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
            AirDropBleScanner.ACTION_BLE_WAKE_MATCH -> {
                if (!AirDropBleScanner.isEnabled(appCtx)) return
                @Suppress("DEPRECATION")
                val results = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(
                        BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
                        ScanResult::class.java,
                    )
                } else {
                    intent.getParcelableArrayListExtra(BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT)
                }
                if (!AirDropBleScanner.shouldTriggerWake(results)) return

                val cached = AirDropController.readCachedState()
                if (cached?.discoverable == true) return
                Log.i("AirDropBleScanner", "Nearby Apple AirDrop BLE beacon detected; posting prompt notification")
                AirDropBleScanner.showPrompt(appCtx)
            }
        }
    }
}
