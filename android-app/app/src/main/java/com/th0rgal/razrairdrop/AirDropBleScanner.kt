package com.th0rgal.razrairdrop

import android.Manifest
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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Hardware-offloaded inbound BLE scanner for Apple Continuity AirDrop beacons
 * (Company ID 0x004C, Type 0x05). When an iPhone/iPad/Mac opens its Share sheet
 * nearby, wakes AirDrop (`airdropctl everyone 2`) automatically so this phone
 * appears in the Apple Share sheet without manual toggling.
 */
object AirDropBleScanner {
    private const val TAG = "AirDropBleScanner"
    private const val PREFS_NAME = "airdrop_ble_wake"
    private const val KEY_ENABLED = "inbound_ble_wake"
    private const val APPLE_COMPANY_ID = 0x004C
    private const val REQ_CODE = 8779
    private const val COOLDOWN_MS = 45_000L
    private const val MIN_RSSI_DBM = -75

    const val ACTION_BLE_WAKE_MATCH = "com.th0rgal.razrairdrop.ACTION_BLE_WAKE_MATCH"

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
            Log.w(TAG, "BLUETOOTH_SCAN not granted; skipping inbound BLE auto-wake")
            return false
        }
        val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Log.w(TAG, "Bluetooth disabled; inbound BLE auto-wake will arm when BT turns on")
            return false
        }
        val scanner = adapter.bluetoothLeScanner ?: run {
            Log.w(TAG, "BluetoothLeScanner unavailable")
            return false
        }

        // Apple Continuity AirDrop wake beacon: Company ID 0x004C, first payload byte 0x05.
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
                Log.i(TAG, "Inbound BLE AirDrop auto-wake armed (hardware-filtered 0x004C/0x05)")
                true
            } else {
                Log.w(TAG, "startScan(PendingIntent) returned error code $rc")
                false
            }
        }.getOrElse { e ->
            Log.w(TAG, "Failed to arm inbound BLE auto-wake", e)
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
            Log.i(TAG, "Inbound BLE AirDrop auto-wake disarmed")
        }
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

                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        val cached = AirDropController.readCachedState()
                        if (cached?.discoverable == true) return@launch
                        Log.i("AirDropBleScanner", "Nearby Apple AirDrop BLE beacon detected; waking for 90 s")
                        val state = AirDropController.everyoneSeconds(90, appCtx)
                        AirDropBleWake.setDiscoverableActive(appCtx, state.discoverable)
                        AirDropController.requestTileSync(appCtx)
                    } catch (e: Exception) {
                        Log.w("AirDropBleScanner", "Failed to auto-wake AirDrop", e)
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
