package com.th0rgal.razrairdrop

import android.Manifest
import android.app.KeyguardManager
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
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Two-stage close-distance Apple Share-Sheet BLE scanner:
 *
 * Stage 1 (Idle / Hardware-Offloaded):
 *   PendingIntent SCAN_MODE_BALANCED with hardware filter on Apple 0x004C / 0x05,
 *   hosted in a silent connectedDevice foreground service so HyperOS never freezes
 *   callbacks while idle battery drain stays negligible.
 *
 * Stage 2 (1.6 s Active Confirmation Burst):
 *   On any valid 0x05 AirDrop TLV above the coarse RSSI gate (threshold - 8 dBm),
 *   launches a 1.6 s SCAN_MODE_LOW_LATENCY direct ScanCallback (no ONE_ADVERTISEMENT
 *   throttling) to verify:
 *     1. Strict Apple Continuity 0x05 TLV (len=0x12, zeros[8], version>=1)
 *     2. Active Share Sheet signature (non-zero contact hashes when enabled + >=2 packets)
 *     3. Close-distance median RSSI >= user threshold (default -60 dBm ≈ ~0.5–1.0 m)
 *     4. Context guards (screen unlocked when enabled, not in pocket, not snoozed)
 *
 * Also supports Live Calibration Mode in Settings so users can measure their exact
 * iPhone/Mac Share-Sheet RSSI at their preferred distance instead of guessing dBm.
 */
object AirDropBleScanner {
    private const val TAG = "AirDropBleScanner"
    private const val PREFS_NAME = "airdrop_ble_wake"
    private const val KEY_ENABLED = "inbound_ble_wake"
    private const val KEY_CLOSE_RSSI_DBM = "close_rssi_dbm"
    private const val KEY_REQUIRE_SHARE_HASH = "require_share_hash"
    private const val KEY_ONLY_UNLOCKED = "only_when_unlocked"
    private const val KEY_ULTRA_CLOSE_AUTO = "ultra_close_auto"
    private const val KEY_USE_NATIVE_XIAOMI_SHARE = "use_native_xiaomi_share"

    private const val APPLE_COMPANY_ID = AppleContinuityAirDrop.APPLE_COMPANY_ID
    private const val REQ_SCAN_MATCH = 8779
    private const val REQ_ENABLE = 8780
    private const val REQ_DISMISS = 8781
    private const val NOTIF_ID = 8782
    private const val CHANNEL_ID = "airdrop_ble_prompt"

    private const val COOLDOWN_MS = 45_000L
    private const val BURST_ATTEMPT_COOLDOWN_MS = 7_500L // keeps Stage-2 well below Android's 5-scans/30s cap
    private const val SNOOZE_MS = 300_000L // 5 min per-sender snooze on "Not now"
    private const val PROMPT_TIMEOUT_MS = 30_000L
    private const val CONFIRM_BURST_MS = 2_400L // fallback ceiling for slow/weak senders
    private const val EARLY_EXIT_MIN_MS = 250L // allows initial proximity sensor reading before early trigger
    private const val EARLY_EXIT_MIN_PACKETS = 3
    private const val STAGE1_MIN_RESTART_MS = 6_500L // stays well under Android's 5-scans/30s limit
    private const val CALIBRATION_TIMEOUT_MS = 60_000L
    private const val COARSE_MARGIN_DBM = 8
    private const val DISMISS_WATCH_MS = 4_500L

    const val ACTION_BLE_WAKE_MATCH = "com.th0rgal.razrairdrop.ACTION_BLE_WAKE_MATCH"
    const val ACTION_BLE_WAKE_ENABLE = "com.th0rgal.razrairdrop.ACTION_BLE_WAKE_ENABLE"
    const val ACTION_BLE_WAKE_DISMISS = "com.th0rgal.razrairdrop.ACTION_BLE_WAKE_DISMISS"
    const val EXTRA_SENDER_KEY = "sender_key"

    data class CalibrationReading(
        val rssi: Int,
        val hasShareSheetHash: Boolean,
        val version: Int,
        val packetCount: Int,
        val timestampMs: Long,
    )

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var scanRegistered = false
    private var stage1Callback: ScanCallback? = null
    private var lastStage1StartElapsedMs: Long = 0L
    private var pendingStage1Resume: Runnable? = null
    private val burstInFlight = AtomicBoolean(false)

    @Volatile
    private var lastWakeElapsedMs: Long = 0L

    @Volatile
    private var lastAutoElapsedMs: Long = 0L

    @Volatile
    private var lastBurstDoneElapsedMs: Long = 0L

    @Volatile
    private var activePromptSenderKey: String? = null

    private val snoozedUntil = HashMap<String, Long>()
    private var dismissWatchCallback: ScanCallback? = null
    private var dismissWatchRunnable: Runnable? = null

    private var calibrationCallback: ScanCallback? = null
    private var calibrationTimeoutRunnable: Runnable? = null
    private var calibrationListener: ((CalibrationReading) -> Unit)? = null
    private var calibrationPacketCount = 0

    // ── User preferences ─────────────────────────────────────────────────────

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        val appCtx = context.applicationContext
        prefs(appCtx).edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) dismissPrompt(appCtx)
        return sync(appCtx)
    }

    fun getCloseThresholdDbm(context: Context): Int =
        prefs(context).getInt(KEY_CLOSE_RSSI_DBM, AppleContinuityAirDrop.DEFAULT_CLOSE_RSSI_DBM)
            .coerceIn(-80, -35)

    fun setCloseThresholdDbm(context: Context, dbm: Int) {
        prefs(context).edit().putInt(KEY_CLOSE_RSSI_DBM, dbm.coerceIn(-80, -35)).apply()
    }

    fun isRequireShareSheetHash(context: Context): Boolean =
        prefs(context).getBoolean(KEY_REQUIRE_SHARE_HASH, true)

    fun setRequireShareSheetHash(context: Context, required: Boolean) {
        prefs(context).edit().putBoolean(KEY_REQUIRE_SHARE_HASH, required).apply()
    }

    fun isOnlyWhenUnlocked(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ONLY_UNLOCKED, true)

    fun setOnlyWhenUnlocked(context: Context, onlyUnlocked: Boolean) {
        prefs(context).edit().putBoolean(KEY_ONLY_UNLOCKED, onlyUnlocked).apply()
    }

    fun isUltraCloseAutoEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ULTRA_CLOSE_AUTO, false)

    fun setUltraCloseAutoEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ULTRA_CLOSE_AUTO, enabled).apply()
    }

    fun isUseNativeXiaomiShare(context: Context): Boolean =
        prefs(context).getBoolean(KEY_USE_NATIVE_XIAOMI_SHARE, false)

    fun setUseNativeXiaomiShare(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_USE_NATIVE_XIAOMI_SHARE, enabled).apply()
    }

    internal suspend fun activateReceiveTarget(appCtx: Context, reason: String) {
        val xosEnabled = AirDropController.readCachedState()?.xosEnabled == true
        if (isUseNativeXiaomiShare(appCtx) && xosEnabled) {
            Log.i(TAG, "$reason: arming native HyperOS Xiaomi Share (Everyone 10 min)")
            AirDropController.armNativeXiaomiShare(appCtx)
        } else {
            Log.i(TAG, "$reason: enabling companion AirDrop for 90 s")
            val state = AirDropController.everyoneSeconds(90, appCtx)
            AirDropBleWake.setDiscoverableActive(appCtx, state.discoverable)
        }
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

    // ── Stage 1: Idle hardware-filtered PendingIntent scan ───────────────────

    private fun scanPendingIntent(appCtx: Context): PendingIntent {
        val intent = Intent(appCtx, AirDropBleScanReceiver::class.java).setAction(ACTION_BLE_WAKE_MATCH)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(appCtx, REQ_SCAN_MATCH, intent, flags)
    }

    /**
     * Hardware-offload filter matching ANY Apple (0x004C) Continuity advertisement
     * with at least 1 byte of payload (wildcard mask 0x00).
     *
     * Avoids two Qualcomm/Android BT controller pitfalls observed on nezha:
     *   1. Offset-0 [0x05, 0x12] masks drop compound Continuity frames (e.g. 0x10 + 0x05).
     *   2. 0-length byteArrayOf() manufacturer masks are silently dropped by APCF.
     */
    private fun buildAirDropFilters(): List<ScanFilter> = listOf(
        ScanFilter.Builder()
            .setManufacturerData(
                APPLE_COMPANY_ID,
                byteArrayOf(0),
                byteArrayOf(0),
            )
            .build(),
    )

    @Suppress("MissingPermission")
    internal fun startScanInternal(context: Context): Boolean = synchronized(lock) {
        val appCtx = context.applicationContext
        if (!hasPermission(appCtx)) return false
        if (isOnlyWhenUnlocked(appCtx) && !isDeviceUnlockedAndAwake(appCtx)) {
            Log.d(TAG, "Device locked/asleep; deferring Stage-1 BLE scan until unlock")
            return true
        }
        if (scanRegistered && stage1Callback != null) return true

        val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) return false
        val scanner = adapter.bluetoothLeScanner ?: return false

        // Rate-limit restarts to stay comfortably under Android's 5-scans/30s cap.
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastStage1StartElapsedMs
        if (lastStage1StartElapsedMs > 0L && elapsed < STAGE1_MIN_RESTART_MS) {
            pendingStage1Resume?.let { mainHandler.removeCallbacks(it) }
            val delayMs = STAGE1_MIN_RESTART_MS - elapsed + 100L
            val retry = Runnable { startScanInternal(appCtx) }
            pendingStage1Resume = retry
            mainHandler.postDelayed(retry, delayMs)
            return true
        }
        pendingStage1Resume?.let { mainHandler.removeCallbacks(it) }
        pendingStage1Resume = null

        // Clean up any legacy PendingIntent scan from earlier versions.
        runCatching { scanner.stopScan(scanPendingIntent(appCtx)) }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setReportDelay(0L)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResults(appCtx, listOf(result))
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                if (results.isNotEmpty()) handleScanResults(appCtx, results)
            }

            override fun onScanFailed(errorCode: Int) {
                Log.w(TAG, "Stage-1 direct BLE scan failed: errorCode=$errorCode")
                synchronized(lock) {
                    scanRegistered = false
                    stage1Callback = null
                }
            }
        }

        return runCatching {
            stage1Callback?.let { prev -> runCatching { scanner.stopScan(prev) } }
            scanner.startScan(buildAirDropFilters(), settings, cb)
            stage1Callback = cb
            scanRegistered = true
            lastStage1StartElapsedMs = SystemClock.elapsedRealtime()
            Log.i(TAG, "Stage-1 direct BLE scan started (BALANCED, reportDelay=0, 0x004C wildcard)")
            true
        }.getOrElse { e ->
            scanRegistered = false
            stage1Callback = null
            Log.w(TAG, "Failed to start Stage-1 BLE scan", e)
            false
        }
    }

    @Suppress("MissingPermission")
    internal fun pauseScanForScreenOff(context: Context) {
        synchronized(lock) {
            val appCtx = context.applicationContext
            if (!isOnlyWhenUnlocked(appCtx)) return
            pendingStage1Resume?.let { mainHandler.removeCallbacks(it) }
            pendingStage1Resume = null
            val cb = stage1Callback ?: return
            stage1Callback = null
            scanRegistered = false
            val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            runCatching {
                btManager?.adapter?.bluetoothLeScanner?.stopScan(cb)
                Log.i(TAG, "Stage-1 BLE scan paused (screen off)")
            }
        }
    }

    internal fun resumeScanIfUnlocked(context: Context) {
        val appCtx = context.applicationContext
        if (!isEnabled(appCtx)) return
        if (isOnlyWhenUnlocked(appCtx) && !isDeviceUnlockedAndAwake(appCtx)) return
        startScanInternal(appCtx)
    }

    @Suppress("MissingPermission")
    internal fun stopScanInternal(context: Context) {
        synchronized(lock) {
            val appCtx = context.applicationContext
            pendingStage1Resume?.let { mainHandler.removeCallbacks(it) }
            pendingStage1Resume = null
            scanRegistered = false
            val cb = stage1Callback
            stage1Callback = null
            stopDismissWatcherLocked(appCtx)
            val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val scanner = btManager?.adapter?.bluetoothLeScanner ?: return
            runCatching {
                if (cb != null) scanner.stopScan(cb)
                scanner.stopScan(scanPendingIntent(appCtx))
                Log.i(TAG, "Stage-1 BLE scan stopped")
            }
        }
    }

    // ── Stage 1 -> Stage 2 Active Confirmation Burst ───────────────────────────

    internal fun handleScanResults(appCtx: Context, results: List<ScanResult>) {
        if (!isEnabled(appCtx)) return
        if (results.isEmpty()) return
        if (calibrationCallback != null || activePromptSenderKey != null) return

        // Fast context gates before spending any confirmation scan radio time
        val cached = AirDropController.readCachedState()
        if (cached?.discoverable == true) return
        if (isOnlyWhenUnlocked(appCtx) && !isDeviceUnlockedAndAwake(appCtx)) return

        val threshold = getCloseThresholdDbm(appCtx)
        val coarseGate = (threshold - COARSE_MARGIN_DBM).coerceAtLeast(-74)
        val requireHash = isRequireShareSheetHash(appCtx)
        val now = SystemClock.elapsedRealtime()

        val initialSamples = mutableListOf<AppleContinuityAirDrop.BurstSample>()
        for (res in results) {
            if (res.rssi !in -126..0 || res.rssi < coarseGate) continue
            val mfg = res.scanRecord?.getManufacturerSpecificData(APPLE_COMPANY_ID)
            val beacon = AppleContinuityAirDrop.parseAirDropBeacon(mfg) ?: continue
            if (requireHash && !beacon.hasNonZeroContactHash) continue
            val addr = res.device?.address ?: continue
            val senderKey = "$addr|${beacon.hashFingerprint}"
            if (isSnoozed(senderKey, now)) continue
            initialSamples += AppleContinuityAirDrop.BurstSample(addr, res.rssi, beacon, now)
        }
        if (initialSamples.isEmpty()) return

        // Global cooldown check before kicking off a confirmation burst
        val wakeCooling = lastWakeElapsedMs > 0L && now - lastWakeElapsedMs < COOLDOWN_MS
        val autoCooling = lastAutoElapsedMs > 0L && now - lastAutoElapsedMs < COOLDOWN_MS
        val burstCooling = lastBurstDoneElapsedMs > 0L && now - lastBurstDoneElapsedMs < BURST_ATTEMPT_COOLDOWN_MS
        if (wakeCooling || autoCooling || burstCooling) return

        // Launch Stage-2 LOW_LATENCY confirmation burst (early-exits in ~250 ms on strong Share Sheet)
        if (!burstInFlight.compareAndSet(false, true)) return
        runConfirmationBurst(appCtx, initialSamples, threshold, requireHash)
    }

    @Suppress("MissingPermission")
    private fun runConfirmationBurst(
        appCtx: Context,
        seedSamples: List<AppleContinuityAirDrop.BurstSample>,
        thresholdDbm: Int,
        requireShareSheetHash: Boolean,
    ) {
        val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = btManager?.adapter?.bluetoothLeScanner
        if (scanner == null || !hasPermission(appCtx)) {
            burstInFlight.set(false)
            return
        }

        val collected = mutableListOf<AppleContinuityAirDrop.BurstSample>()
        synchronized(collected) { collected.addAll(seedSamples) }

        val burstStartMs = SystemClock.elapsedRealtime()
        val finished = AtomicBoolean(false)
        val pocketCovered = AtomicBoolean(false)
        val sensorMgr = appCtx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val proxSensor = sensorMgr?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        val proxListener = if (proxSensor != null) {
            object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    val v = event?.values?.firstOrNull() ?: return
                    if (v < proxSensor.maximumRange && v < 2.0f) {
                        pocketCovered.set(true)
                    }
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }.also {
                runCatching { sensorMgr.registerListener(it, proxSensor, SensorManager.SENSOR_DELAY_UI) }
            }
        } else {
            null
        }

        // Pass emptyList() (no APCF hardware filter) for the short Stage-2 burst:
        // Qualcomm APCF silently drops 0-byte manufacturer filters, whereas software
        // filtering on getManufacturerSpecificData(0x004C) delivers every standalone
        // and compound Continuity packet reliably.
        val burstSettings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .setReportDelay(0L)
            .build()

        lateinit var cb: ScanCallback
        lateinit var timeoutRunnable: Runnable

        fun finishBurst(early: Boolean) {
            if (!finished.compareAndSet(false, true)) return
            mainHandler.removeCallbacks(timeoutRunnable)
            runCatching { scanner.stopScan(cb) }
            proxListener?.let { runCatching { sensorMgr?.unregisterListener(it) } }
            val elapsedMs = SystemClock.elapsedRealtime() - burstStartMs
            lastBurstDoneElapsedMs = SystemClock.elapsedRealtime()
            burstInFlight.set(false)

            if (!isEnabled(appCtx)) return
            if (AirDropController.readCachedState()?.discoverable == true) return
            if (pocketCovered.get()) {
                Log.i(TAG, "Stage-2 suppressed: proximity sensor indicates device is in pocket")
                return
            }
            if (isOnlyWhenUnlocked(appCtx) && !isDeviceUnlockedAndAwake(appCtx)) {
                Log.i(TAG, "Stage-2 suppressed: device locked")
                return
            }

            val snapshot = synchronized(collected) { collected.toList() }
            val decision = AppleContinuityAirDrop.evaluateBurst(
                samples = snapshot,
                thresholdDbm = thresholdDbm,
                ultraCloseDbm = AppleContinuityAirDrop.ULTRA_CLOSE_RSSI_DBM,
                minPackets = AppleContinuityAirDrop.MIN_BURST_PACKETS,
                requireShareSheetHash = requireShareSheetHash,
            )

            if (!decision.shouldTrigger) {
                Log.d(
                    TAG,
                    "Stage-2 rejected (${decision.rejectReason}): median=${decision.medianRssi} dBm pkts=${decision.packetCount} hash=${decision.hasContactHash} (${elapsedMs} ms)",
                )
                return
            }

            val now = SystemClock.elapsedRealtime()
            if (isSnoozed(decision.senderKey, now)) return

            if (decision.autoEnableUltraClose && isUltraCloseAutoEnabled(appCtx) &&
                (lastAutoElapsedMs == 0L || now - lastAutoElapsedMs >= COOLDOWN_MS)
            ) {
                lastAutoElapsedMs = now
                lastWakeElapsedMs = now
                Log.i(
                    TAG,
                    "Stage-2 ULTRA-CLOSE auto-enable: median=${decision.medianRssi} dBm pkts=${decision.packetCount} (${elapsedMs} ms, early=$early)",
                )
                ioScope.launch {
                    runCatching {
                        activateReceiveTarget(appCtx, "Ultra-close auto-enable")
                    }.onFailure { Log.w(TAG, "Ultra-close auto-enable failed", it) }
                }
                return
            }

            if (lastWakeElapsedMs > 0L && now - lastWakeElapsedMs < COOLDOWN_MS) return
            lastWakeElapsedMs = now
            Log.i(
                TAG,
                "Stage-2 CONFIRMED close Apple Share Sheet: median=${decision.medianRssi} dBm pkts=${decision.packetCount} (${elapsedMs} ms, early=$early); posting prompt",
            )
            showPrompt(appCtx, decision.medianRssi, decision.senderKey)
            startAutoDismissWatcher(appCtx, decision.senderKey)
        }

        timeoutRunnable = Runnable { finishBurst(early = false) }

        cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (finished.get()) return
                val mfg = result.scanRecord?.getManufacturerSpecificData(APPLE_COMPANY_ID) ?: return
                val beacon = AppleContinuityAirDrop.parseAirDropBeacon(mfg) ?: return
                val addr = result.device?.address ?: return
                val nowMs = SystemClock.elapsedRealtime()
                val sample = AppleContinuityAirDrop.BurstSample(
                    address = addr,
                    rssi = result.rssi,
                    beacon = beacon,
                    timestampMs = nowMs,
                )
                val snapshot = synchronized(collected) {
                    collected.add(sample)
                    if (nowMs - burstStartMs >= EARLY_EXIT_MIN_MS && collected.size >= EARLY_EXIT_MIN_PACKETS) {
                        collected.toList()
                    } else {
                        null
                    }
                }
                if (snapshot != null && !pocketCovered.get()) {
                    val quick = AppleContinuityAirDrop.evaluateBurst(
                        samples = snapshot,
                        thresholdDbm = thresholdDbm,
                        ultraCloseDbm = AppleContinuityAirDrop.ULTRA_CLOSE_RSSI_DBM,
                        minPackets = EARLY_EXIT_MIN_PACKETS,
                        requireShareSheetHash = requireShareSheetHash,
                    )
                    if (quick.shouldTrigger && !isSnoozed(quick.senderKey, nowMs)) {
                        mainHandler.post { finishBurst(early = true) }
                    }
                }
            }
        }

        val started = runCatching {
            scanner.startScan(emptyList(), burstSettings, cb)
            true
        }.getOrElse { e ->
            Log.w(TAG, "Stage-2 confirmation burst startScan failed", e)
            false
        }
        if (!started) {
            proxListener?.let { runCatching { sensorMgr?.unregisterListener(it) } }
            lastBurstDoneElapsedMs = SystemClock.elapsedRealtime()
            burstInFlight.set(false)
            return
        }

        mainHandler.postDelayed(timeoutRunnable, CONFIRM_BURST_MS)
    }

    /**
     * While the prompt notification is visible, watch briefly for the Share Sheet
     * beacon to vanish. If no 0x05 packet arrives for DISMISS_WATCH_MS, cancel the
     * prompt automatically because the sender closed their Share Sheet and reset
     * the global prompt cooldown so reopening Share Sheet triggers immediately.
     */
    @Suppress("MissingPermission")
    private fun startAutoDismissWatcher(appCtx: Context, senderKey: String) {
        synchronized(lock) {
            stopDismissWatcherLocked(appCtx)
            val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val scanner = btManager?.adapter?.bluetoothLeScanner ?: return
            if (!hasPermission(appCtx)) return

            var lastSeenMs = SystemClock.elapsedRealtime()
            val cb = object : ScanCallback() {
                override fun onScanResult(callbackType: Int, result: ScanResult) {
                    val mfg = result.scanRecord?.getManufacturerSpecificData(APPLE_COMPANY_ID) ?: return
                    val beacon = AppleContinuityAirDrop.parseAirDropBeacon(mfg) ?: return
                    val addr = result.device?.address ?: return
                    if ("$addr|${beacon.hashFingerprint}" == senderKey) {
                        lastSeenMs = SystemClock.elapsedRealtime()
                    }
                }
            }
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .build()

            val ok = runCatching {
                scanner.startScan(emptyList(), settings, cb)
                true
            }.getOrDefault(false)
            if (!ok) return

            dismissWatchCallback = cb
            val startedAt = SystemClock.elapsedRealtime()
            val checker = object : Runnable {
                override fun run() {
                    val now = SystemClock.elapsedRealtime()
                    if (activePromptSenderKey != senderKey || now - startedAt >= PROMPT_TIMEOUT_MS) {
                        synchronized(lock) { stopDismissWatcherLocked(appCtx) }
                        return
                    }
                    if (now - lastSeenMs >= DISMISS_WATCH_MS) {
                        Log.i(TAG, "Share Sheet beacon ended; auto-dismissing prompt & clearing cooldown")
                        dismissPrompt(appCtx, clearCooldown = true)
                        return
                    }
                    mainHandler.postDelayed(this, 1_500L)
                }
            }
            dismissWatchRunnable = checker
            mainHandler.postDelayed(checker, DISMISS_WATCH_MS)
        }
    }

    @Suppress("MissingPermission")
    private fun stopDismissWatcherLocked(appCtx: Context) {
        dismissWatchRunnable?.let { mainHandler.removeCallbacks(it) }
        dismissWatchRunnable = null
        val cb = dismissWatchCallback
        dismissWatchCallback = null
        if (cb != null) {
            val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            runCatching { btManager?.adapter?.bluetoothLeScanner?.stopScan(cb) }
        }
    }

    // ── Live Calibration Mode (Settings UI) ──────────────────────────────────

    @Suppress("MissingPermission")
    fun startCalibration(context: Context, onReading: (CalibrationReading) -> Unit): Boolean {
        val appCtx = context.applicationContext
        if (!hasPermission(appCtx)) return false
        val btManager = appCtx.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val scanner = btManager?.adapter?.bluetoothLeScanner ?: return false

        stopCalibration(appCtx)
        calibrationPacketCount = 0
        calibrationListener = onReading

        // Unfiltered direct ScanCallback avoids Qualcomm APCF 0-byte mask bugs;
        // auto-stops after 60 s so HyperOS BtScan.ScanManager never throttles it.
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val mfg = result.scanRecord?.getManufacturerSpecificData(APPLE_COMPANY_ID) ?: return
                val beacon = AppleContinuityAirDrop.parseAirDropBeacon(mfg) ?: return
                if (result.rssi !in -126..0) return
                calibrationPacketCount += 1
                val reading = CalibrationReading(
                    rssi = result.rssi,
                    hasShareSheetHash = beacon.hasNonZeroContactHash,
                    version = beacon.version,
                    packetCount = calibrationPacketCount,
                    timestampMs = SystemClock.elapsedRealtime(),
                )
                mainHandler.post { calibrationListener?.invoke(reading) }
            }
        }
        return runCatching {
            scanner.startScan(emptyList(), settings, cb)
            calibrationCallback = cb
            val timeout = Runnable {
                Log.i(TAG, "Live calibration auto-stopped after ${CALIBRATION_TIMEOUT_MS / 1000}s")
                stopCalibration(appCtx)
            }
            calibrationTimeoutRunnable = timeout
            mainHandler.postDelayed(timeout, CALIBRATION_TIMEOUT_MS)
            true
        }.getOrElse { e ->
            Log.w(TAG, "Failed starting calibration scan", e)
            false
        }
    }

    @Suppress("MissingPermission")
    fun stopCalibration(context: Context) {
        calibrationTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        calibrationTimeoutRunnable = null
        calibrationListener = null
        val cb = calibrationCallback ?: return
        calibrationCallback = null
        val btManager = context.applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        runCatching { btManager?.adapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    // ── Helpers & Notifications ──────────────────────────────────────────────

    private fun isDeviceUnlockedAndAwake(appCtx: Context): Boolean {
        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) return false
        val km = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && km.isKeyguardLocked) return false
        return true
    }

    private fun isSnoozed(senderKey: String, nowElapsedMs: Long): Boolean = synchronized(lock) {
        val until = snoozedUntil[senderKey] ?: return false
        if (nowElapsedMs >= until) {
            snoozedUntil.remove(senderKey)
            false
        } else {
            true
        }
    }

    internal fun snoozeSender(senderKey: String?) {
        if (senderKey.isNullOrBlank()) return
        synchronized(lock) {
            snoozedUntil[senderKey] = SystemClock.elapsedRealtime() + SNOOZE_MS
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
                description = "Asks whether to enable AirDrop when a close Apple device opens Share"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            },
        )
    }

    @Suppress("MissingPermission")
    internal fun showPrompt(context: Context, medianRssi: Int? = null, senderKey: String? = null) {
        val appCtx = context.applicationContext
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "POST_NOTIFICATIONS not granted; cannot show BLE AirDrop prompt")
            return
        }
        ensurePromptChannel(appCtx)
        activePromptSenderKey = senderKey

        val enablePi = PendingIntent.getBroadcast(
            appCtx,
            REQ_ENABLE,
            Intent(appCtx, AirDropBleScanReceiver::class.java).setAction(ACTION_BLE_WAKE_ENABLE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismissIntent = Intent(appCtx, AirDropBleScanReceiver::class.java)
            .setAction(ACTION_BLE_WAKE_DISMISS)
            .apply { if (!senderKey.isNullOrBlank()) putExtra(EXTRA_SENDER_KEY, senderKey) }
        val dismissPi = PendingIntent.getBroadcast(
            appCtx,
            REQ_DISMISS,
            dismissIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val body = if (medianRssi != null) {
            "Close Apple Share Sheet detected ($medianRssi dBm). Enable AirDrop for 90 s?"
        } else {
            "Close Apple Share Sheet detected. Enable AirDrop for 90 s?"
        }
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

    internal fun dismissPrompt(context: Context, clearCooldown: Boolean = false) {
        val appCtx = context.applicationContext
        activePromptSenderKey = null
        if (clearCooldown) {
            lastWakeElapsedMs = 0L
        }
        synchronized(lock) { stopDismissWatcherLocked(appCtx) }
        NotificationManagerCompat.from(appCtx).cancel(NOTIF_ID)
    }
}

/**
 * Lightweight connectedDevice foreground service keeping the hardware-filtered
 * BLE AirDrop listener alive when the app is closed on HyperOS / Android 16+.
 * Pauses Stage-1 scanning after screen-off (when only_when_unlocked is enabled)
 * and resumes immediately on unlock for near-zero screen-off battery drain.
 */
class AirDropBleMonitorService : Service() {

    private val retryHandler = Handler(Looper.getMainLooper())
    private var screenReceiverRegistered = false
    private val screenOffPauseRunnable = Runnable {
        AirDropBleScanner.pauseScanForScreenOff(applicationContext)
    }
    private val screenOnResumeRunnable = Runnable {
        AirDropBleScanner.resumeScanIfUnlocked(applicationContext)
    }
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    retryHandler.removeCallbacks(screenOnResumeRunnable)
                    retryHandler.removeCallbacks(screenOffPauseRunnable)
                    retryHandler.postDelayed(screenOffPauseRunnable, 4_000L)
                }
                Intent.ACTION_USER_PRESENT -> {
                    retryHandler.removeCallbacks(screenOffPauseRunnable)
                    retryHandler.removeCallbacks(screenOnResumeRunnable)
                    AirDropBleScanner.resumeScanIfUnlocked(applicationContext)
                }
                Intent.ACTION_SCREEN_ON -> {
                    retryHandler.removeCallbacks(screenOffPauseRunnable)
                    AirDropBleScanner.resumeScanIfUnlocked(applicationContext)
                    // HyperOS fast/biometric unlock can fire ACTION_SCREEN_ON briefly before
                    // KeyguardManager clears isKeyguardLocked (and skip ACTION_USER_PRESENT).
                    retryHandler.removeCallbacks(screenOnResumeRunnable)
                    retryHandler.postDelayed(screenOnResumeRunnable, 600L)
                    retryHandler.postDelayed(screenOnResumeRunnable, 1_500L)
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatching {
            ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            screenReceiverRegistered = true
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP || !AirDropBleScanner.isEnabled(applicationContext)) {
            retryHandler.removeCallbacksAndMessages(null)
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

        if (!AirDropBleScanner.startScanInternal(applicationContext)) {
            Log.w(TAG, "BLE scan start failed; retrying in 5 s")
            retryHandler.postDelayed({
                if (AirDropBleScanner.isEnabled(applicationContext)) {
                    AirDropBleScanner.startScanInternal(applicationContext)
                }
            }, 5_000L)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        retryHandler.removeCallbacksAndMessages(null)
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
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
                    description = "Silent background listener for nearby Apple devices"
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
            .setContentText("Listening for Apple devices nearby")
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
                val senderKey = intent.getStringExtra(AirDropBleScanner.EXTRA_SENDER_KEY)
                AirDropBleScanner.snoozeSender(senderKey)
                AirDropBleScanner.dismissPrompt(appCtx)
            }
            AirDropBleScanner.ACTION_BLE_WAKE_ENABLE -> {
                AirDropBleScanner.dismissPrompt(appCtx)
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        AirDropBleScanner.activateReceiveTarget(appCtx, "User confirmed BLE prompt")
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
