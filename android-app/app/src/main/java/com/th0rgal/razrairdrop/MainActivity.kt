package com.th0rgal.razrairdrop

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.th0rgal.razrairdrop.ui.theme.DEFAULT_UI_SCALE
import com.th0rgal.razrairdrop.ui.theme.LocalOrbPalette
import com.th0rgal.razrairdrop.ui.theme.AirDropTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results[Manifest.permission.BLUETOOTH_ADVERTISE] == true) {
            AirDropController.readCachedState()?.let { state ->
                AirDropBleWake.setDiscoverableActive(applicationContext, state.discoverable)
            }
        }
        if (results[Manifest.permission.BLUETOOTH_SCAN] == true) {
            AirDropBleScanner.sync(applicationContext)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AirDropLiveAlert.hide(this)  // clear any stale/stuck transfer notification
        AirDropTransferService.sweepStale(this)
        AirDropBroadcastReceiver.ensureIncomingChannel(this)
        AirDropLiveAlert.ensureChannel(this)
        AirDropBleScanner.sync(applicationContext)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        val missingPermissions = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.BLUETOOTH_ADVERTISE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.BLUETOOTH_SCAN)
                != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.BLUETOOTH_SCAN)
            }
        }
        if (missingPermissions.isNotEmpty()) {
            permissionLauncher.launch(missingPermissions.toTypedArray())
        }

        setContent {
            val useDark = isSystemInDarkTheme()
            SideEffect {
                enableEdgeToEdge(
                    statusBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                    navigationBarStyle = if (useDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    },
                )
            }

            val uiPrefs = remember { getSharedPreferences("ui_prefs", MODE_PRIVATE) }
            var dynamicColor by remember { mutableStateOf(uiPrefs.getBoolean("dynamic_color", true)) }
            var uiScale by remember { mutableStateOf(uiPrefs.getFloat("ui_scale", DEFAULT_UI_SCALE)) }
            AirDropTheme(darkTheme = useDark, dynamicColor = dynamicColor, uiScale = uiScale) {
                AirDropSettingsScreen(
                    uiScale = uiScale,
                    onUiScaleChange = {
                        uiScale = it
                        uiPrefs.edit().putFloat("ui_scale", it).apply()
                    },
                    dynamicColor = dynamicColor,
                    onDynamicColorChange = {
                        dynamicColor = it
                        uiPrefs.edit().putBoolean("dynamic_color", it).apply()
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun AirDropSettingsScreen(
    dynamicColor: Boolean,
    onDynamicColorChange: (Boolean) -> Unit,
    uiScale: Float,
    onUiScaleChange: (Float) -> Unit,
) {
    val palette = LocalOrbPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val initialCached = remember { AirDropController.readCachedState() }
    var state by remember { mutableStateOf(initialCached ?: AirDropState()) }
    var busy by remember { mutableStateOf(false) }
    var scanning by remember { mutableStateOf(false) }
    var scannedPeers by remember { mutableStateOf<List<AirDropPeer>>(emptyList()) }
    var feedback by remember { mutableStateOf<String?>(null) }

    var nameInput by remember { mutableStateOf(state.deviceName) }
    var channelInput by remember { mutableIntStateOf(state.channel) }
    var autoStartInput by remember { mutableStateOf(state.autoStart) }
    var wifiOffInput by remember { mutableStateOf(state.wifiOffAuto) }
    var xiaomiShareSyncInput by remember { mutableStateOf(state.xiaomiShareSync) }
    var configDirty by remember { mutableStateOf(false) }

    var tab by rememberSaveable { mutableIntStateOf(0) }
    var logsText by remember { mutableStateOf("") }

    fun syncInputsFrom(s: AirDropState) {
        if (!configDirty) {
            nameInput = s.deviceName
            channelInput = s.channel
            autoStartInput = s.autoStart
            wifiOffInput = s.wifiOffAuto
            xiaomiShareSyncInput = s.xiaomiShareSync
        }
    }

    fun applyState(s: AirDropState, syncInputs: Boolean = true) {
        state = s
        if (syncInputs) {
            syncInputsFrom(s)
        }
        AirDropBleWake.setDiscoverableActive(context, s.discoverable)
    }

    LaunchedEffect(tab) {
        if (tab == 2) {
            logsText = "Loading…"
            logsText = AirDropController.readLogs()
        }
    }

    // Initial live fetch + gentle periodic refresh while screen is visible
    LaunchedEffect(Unit) {
        initialCached?.let { AirDropBleWake.setDiscoverableActive(context, it.discoverable) }
        val initial = AirDropController.getStatus()
        applyState(initial)
        while (true) {
            delay(3500)
            if (!busy && !scanning) {
                val fresh = AirDropController.readCachedState() ?: AirDropController.getStatus()
                applyState(fresh)
            }
        }
    }

    val effectivePeers = remember(state.peers, scannedPeers) {
        val byKey = linkedMapOf<String, AirDropPeer>()
        scannedPeers.forEach { byKey[it.mac ?: it.id] = it }
        state.peers.forEach { p ->
            val key = p.mac ?: p.id
            val existing = byKey[key]
            if (existing == null) {
                byKey[key] = p
            } else {
                byKey[key] = existing.copy(
                    name = existing.name.ifBlank { p.name },
                    rssi = p.rssi ?: existing.rssi,
                )
            }
        }
        byKey.values.toList()
    }

    LaunchedEffect(effectivePeers) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            AirDropDirectShare.publishPeers(context, effectivePeers)
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg),
        contentAlignment = Alignment.TopCenter,
    ) {
        val cutoutPadding = WindowInsets.displayCutout.asPaddingValues()
        val cutoutBottom = cutoutPadding.calculateBottomPadding()
        val isWideScreen = maxWidth >= 640.dp
        val isCoverScreen = !isWideScreen &&
            (maxHeight < 620.dp || maxWidth < 380.dp || cutoutBottom > 0.dp)
        val horizontalPad = if (isCoverScreen) 14.dp else 18.dp
        val bottomSafePad = if (isCoverScreen) 92.dp else 28.dp

        Column(
            modifier = Modifier
                .fillMaxHeight()
                .widthIn(max = 640.dp) // M3: do not stretch content across wide windows
                .fillMaxWidth()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = horizontalPad)
                .padding(top = if (isCoverScreen) 8.dp else 14.dp, bottom = bottomSafePad),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val statusLabel = when {
                        busy || scanning -> "Working"
                        !state.moduleInstalled || !state.rootAvailable -> "Unavailable"
                        state.discoverable -> "Discoverable"
                        else -> "Off"
                    }
                    Box(
                        modifier = Modifier
                            .semantics { contentDescription = "AirDrop status: $statusLabel" }
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(
                                when {
                                    busy || scanning -> palette.amber
                                    !state.moduleInstalled || !state.rootAvailable -> palette.red
                                    state.discoverable -> palette.green
                                    else -> palette.fgSubtle
                                }
                            ),
                    )
                    Text(
                        text = "AirDrop",
                        style = MaterialTheme.typography.headlineSmall,
                        color = palette.fgStrong,
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IconButton(
                        onClick = {
                            scope.launch {
                                busy = true
                                applyState(AirDropController.getStatus())
                                busy = false
                            }
                        },
                        enabled = !busy,
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh status",
                            tint = palette.fgMuted,
                        )
                    }
                }
            }

            PrimaryTabRow(
                selectedTabIndex = tab,
                containerColor = Color.Transparent,
            ) {
                listOf("Home", "Settings", "Debug").forEachIndexed { i, label ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(label) })
                }
            }

            if (tab == 2) {
                DebugPanel(
                    state = state,
                    logsText = logsText,
                    onRefresh = {
                        scope.launch {
                            logsText = "Loading…"
                            applyState(AirDropController.getStatus(), syncInputs = false)
                            logsText = AirDropController.readLogs()
                        }
                    },
                )
            }

            if (tab == 0) {

            // Hero status card + primary CTA
            OrbCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // User-provided Xiaomi 17 Ultra circular hardware badge (preserved regardless of custom device name).
                        Surface(
                            modifier = Modifier.size(60.dp),
                            shape = CircleShape,
                            color = Color.White,
                            border = BorderStroke(
                                width = if (state.discoverable) 2.dp else 1.dp,
                                color = if (state.discoverable) palette.blue else palette.border,
                            ),
                            shadowElevation = 2.dp,
                        ) {
                            androidx.compose.foundation.Image(
                                painter = androidx.compose.ui.res.painterResource(R.drawable.ic_device_xiaomi_17_ultra),
                                contentDescription = state.deviceName,
                                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(CircleShape),
                            )
                        }

                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = when {
                                    !state.rootAvailable -> "Root Required"
                                    !state.moduleInstalled -> "Module Not Installed"
                                    busy -> "Updating Radio…"
                                    state.discoverable -> "Discoverable"
                                    else -> "Off"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.fgStrong,
                            )
                            Text(
                                text = when {
                                    !state.rootAvailable -> "Grant root access"
                                    !state.moduleInstalled -> "Flash the module, then reboot"
                                    state.discoverable -> "${state.deviceName} · ${state.mode.label}"
                                    else -> "${state.deviceName} · Idle"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.fgMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (busy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = palette.fgStrong,
                            )
                        }
                    }

                    Text(
                        text = state.statusLine(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.fgMuted,
                    )

                    // Telemetry chips
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        StatusChip(
                            text = if (state.driverLoaded) "AWDL driver" else "Stock driver",
                            dotColor = if (state.driverLoaded) palette.green else palette.amber,
                        )
                        StatusChip(
                            text = "Ch ${state.channel} · ${state.freq} MHz",
                            dotColor = if (state.awdlEnabled) palette.blue else palette.fgSubtle,
                        )
                        StatusChip(
                            text = "${effectivePeers.size} peers",
                            dotColor = if (effectivePeers.isNotEmpty()) palette.green else palette.fgSubtle,
                        )
                    }

                    // Primary Monochrome CTA
                    val wifiPrefs = remember { context.getSharedPreferences("ui_prefs", android.content.Context.MODE_PRIVATE) }
                    var showWifiNote by remember { mutableStateOf(false) }
                    val doToggle: () -> Unit = {
                        scope.launch {
                            busy = true
                            feedback = null
                            applyState(AirDropController.toggle(context))
                            busy = false
                        }
                    }
                    if (showWifiNote) {
                        AlertDialog(
                            onDismissRequest = { showWifiNote = false },
                            title = { Text("Wi-Fi may turn off") },
                            text = {
                                Text(
                                    "If Wi-Fi is connected on 5 GHz, AirDrop turns it off while it is on, " +
                                        "because running both has crashed the Wi-Fi firmware. " +
                                        "Wi-Fi comes back when AirDrop turns off. " +
                                        "You can change this in Settings."
                                )
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    wifiPrefs.edit().putBoolean("wifi_note_seen", true).apply()
                                    showWifiNote = false
                                    doToggle()
                                }) { Text("Got it") }
                            },
                            dismissButton = {
                                TextButton(onClick = { showWifiNote = false }) { Text("Cancel") }
                            },
                        )
                    }
                    Button(
                        onClick = {
                            if (!state.discoverable && state.wifiOffAuto &&
                                !wifiPrefs.getBoolean("wifi_note_seen", false)
                            ) showWifiNote = true else doToggle()
                        },
                        enabled = !busy && state.moduleInstalled && state.rootAvailable,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Icon(
                            imageVector = if (state.discoverable) Icons.Rounded.WifiTetheringOff else Icons.Rounded.WifiTethering,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (state.discoverable) "Turn Off AirDrop" else "Everyone for 10 minutes",
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    // "Everyone for 10 minutes" countdown + extend
                    if (state.discoverable && state.everyoneUntil > 0L) {
                        var nowSecs by remember { mutableStateOf(System.currentTimeMillis() / 1000) }
                        LaunchedEffect(state.everyoneUntil) {
                            while (true) {
                                nowSecs = System.currentTimeMillis() / 1000
                                kotlinx.coroutines.delay(1000)
                            }
                        }
                        val left = (state.everyoneUntil - nowSecs).coerceAtLeast(0)
                        LaunchedEffect(left == 0L) {
                            if (left == 0L) {
                                kotlinx.coroutines.delay(2500)
                                applyState(AirDropController.getStatus(), syncInputs = false)
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (left > 0L) "Everyone · %d:%02d left".format(left / 60, left % 60) else "Turning off\u2026",
                                style = MaterialTheme.typography.bodyMedium,
                                color = palette.fgStrong,
                            )
                            FilledTonalButton(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        applyState(AirDropController.everyone(10, context), syncInputs = false)
                                        busy = false
                                    }
                                },
                                enabled = !busy,
                            ) { Text("Extend 10 min") }
                        }
                    }

                    // Error / feedback line
                    val banner = feedback ?: state.lastError.takeIf { it.isNotBlank() }
                    if (banner != null) {
                        Text(
                            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            text = banner,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.lastError.isNotBlank() && feedback == null) palette.red else palette.fgMuted,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                }
            }

            // Heads-up prompts need the channel at High importance; some ROMs lower it silently.
            if (AirDropBroadcastReceiver.incomingChannelDemoted(context)) {
                OrbCard(borderColor = palette.blue) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SectionHeader("NOTIFICATIONS")
                        Text(
                            text = "Incoming requests aren't set to pop up. Turn on \"Floating / pop-up\" and \"Lock screen\" for this channel.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.fgStrong,
                        )
                        OutlinedButton(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                                            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                            .putExtra(Settings.EXTRA_CHANNEL_ID, AirDropBroadcastReceiver.CHANNEL_ID),
                                    )
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Open notification settings") }
                    }
                }
            }

            // Pending incoming Ask-mode request card
            if (state.pendingRequest.isNotBlank()) {
                OrbCard(borderColor = palette.blue) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionHeader("INCOMING TRANSFER")
                        Text(
                            text = state.pendingRequest,
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.fgStrong,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        AirDropController.declineIncoming(context)
                                        applyState(AirDropController.getStatus(), syncInputs = false)
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, palette.red),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = palette.red),
                            ) {
                                Text("Decline")
                            }
                            Button(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        AirDropController.acceptIncoming(context)
                                        applyState(AirDropController.getStatus(), syncInputs = false)
                                        busy = false
                                    }
                                },
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.green,
                                    contentColor = Color.White,
                                ),
                            ) {
                                Text("Accept")
                            }
                        }
                    }
                }
            }

            // Receiving Mode Segmented Selector
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader("RECEIVE")
                val modes = ReceiveMode.entries
                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    modes.forEachIndexed { index, mode ->
                        SegmentedButton(
                            selected = state.mode == mode,
                            onClick = {
                                scope.launch {
                                    busy = true
                                    feedback = null
                                    applyState(AirDropController.setMode(mode, context))
                                    busy = false
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                            enabled = !busy && state.moduleInstalled,
                            label = { Text(mode.label) },
                        )
                    }
                }
            }

            // Nearby Peers
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    SectionHeader("NEARBY")
                    TextButton(
                        onClick = {
                            scope.launch {
                                scanning = true
                                feedback = null
                                val (found, err) = AirDropController.browse(8)
                                scannedPeers = found
                                if (err != null) feedback = err
                                applyState(AirDropController.getStatus(), syncInputs = false)
                                scanning = false
                            }
                        },
                        enabled = !scanning && !busy && state.moduleInstalled,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                    ) {
                        if (scanning) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.8.dp,
                                color = palette.blue,
                            )
                            Spacer(Modifier.width(6.dp))
                            Text("Scanning…", color = palette.blue, fontSize = 12.sp)
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Radar,
                                contentDescription = null,
                                tint = palette.blue,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Text("Scan", color = palette.blue, fontSize = 12.sp)
                        }
                    }
                }

                OrbCard {
                    if (effectivePeers.isEmpty()) {
                        Text(
                            text = "No devices yet. Tap Scan.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = palette.fgMuted,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            effectivePeers.forEachIndexed { idx, peer ->
                                if (idx > 0) HorizontalDivider(color = palette.border, thickness = 1.dp)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        modifier = Modifier.weight(1f),
                                    ) {
                                        Icon(
                                            imageVector = when (peer.kind) {
                                                DeviceKind.PHONE -> Icons.Rounded.Smartphone
                                                DeviceKind.LAPTOP -> Icons.Rounded.LaptopMac
                                                DeviceKind.TABLET -> Icons.Rounded.TabletMac
                                                DeviceKind.OTHER -> Icons.Rounded.Devices
                                            },
                                            contentDescription = null,
                                            tint = if (peer.discoveredViaAirDrop) palette.green else palette.fgMuted,
                                            modifier = Modifier.size(20.dp),
                                        )
                                        Column {
                                            Text(
                                                text = peer.displayTitle,
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Medium,
                                                color = palette.fgStrong,
                                            )
                                            peer.mac?.let { mac ->
                                                Text(
                                                    text = mac,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.sp,
                                                    color = palette.fgSubtle,
                                                )
                                            }
                                        }
                                    }
                                    peer.rssi?.let { rssi ->
                                        Text(
                                            text = "$rssi dBm",
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 11.sp,
                                            color = palette.fgMuted,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            }

            if (tab == 1) {

            // Configuration Card
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OrbCard {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedTextField(
                            value = nameInput,
                            onValueChange = { nameInput = it; configDirty = true },
                            label = { Text("Device name") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        )

                        // AWDL Channel picker
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Channel (6 keeps Wi-Fi stable)",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.fgMuted,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                listOf(
                                    149 to "Ch 149 · 5 GHz (fastest)",
                                    44 to "Ch 44 · 5 GHz (EU / JP)",
                                    6 to "Ch 6 · 2.4 GHz (fallback)",
                                ).forEach { (ch, label) ->
                                    FilterChip(
                                        selected = channelInput == ch,
                                        onClick = { channelInput = ch; configDirty = true },
                                        label = { Text(label, fontSize = 12.sp) },
                                    )
                                }
                            }
                        }

                        // UI size
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "UI size",
                                style = MaterialTheme.typography.bodySmall,
                                color = palette.fgMuted,
                            )
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(0.9f to "90%", 1.0f to "100%", 1.05f to "105%", 1.15f to "115%").forEach { (v, label) ->
                                    FilterChip(
                                        selected = kotlin.math.abs(uiScale - v) < 0.005f,
                                        onClick = { onUiScaleChange(v) },
                                        label = { Text(label) },
                                    )
                                }
                            }
                        }

                        // Material You colors
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Use system colors",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgStrong,
                                )
                            }
                            Switch(checked = dynamicColor, onCheckedChange = onDynamicColorChange)
                        }

                        // Auto-start on boot
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Start on boot",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgStrong,
                                )
                                Text(
                                    text = "Restore after reboot",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.fgMuted,
                                )
                            }
                            Switch(
                                checked = autoStartInput,
                                onCheckedChange = { autoStartInput = it; configDirty = true },
                            )
                        }

                        // Wi-Fi coexistence
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = "Turn Wi-Fi off while AirDrop is on",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgStrong,
                                )
                                Text(
                                    text = "Only when Wi-Fi is on 5 GHz with Ch 149 (avoids Wi-Fi disconnects; Ch 6 keeps Wi-Fi on). Wi-Fi comes back when AirDrop turns off.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.fgMuted,
                                )
                            }
                            Switch(
                                checked = wifiOffInput,
                                onCheckedChange = { wifiOffInput = it; configDirty = true },
                            )
                        }

                        // Inbound BLE Nearby AirDrop Prompt
                        var bleAutoWake by remember { mutableStateOf(AirDropBleScanner.isEnabled(context)) }
                        var closeRssiDbm by remember { mutableIntStateOf(AirDropBleScanner.getCloseThresholdDbm(context)) }
                        var requireShareHash by remember { mutableStateOf(AirDropBleScanner.isRequireShareSheetHash(context)) }
                        var onlyWhenUnlocked by remember { mutableStateOf(AirDropBleScanner.isOnlyWhenUnlocked(context)) }
                        var ultraCloseAuto by remember { mutableStateOf(AirDropBleScanner.isUltraCloseAutoEnabled(context)) }
                        var calibrating by remember { mutableStateOf(false) }
                        var calReading by remember { mutableStateOf<AirDropBleScanner.CalibrationReading?>(null) }

                        DisposableEffect(calibrating) {
                            if (calibrating) {
                                calReading = null
                                val started = AirDropBleScanner.startCalibration(context) { reading ->
                                    calReading = reading
                                }
                                if (!started) {
                                    calibrating = false
                                    feedback = "Grant Nearby devices permission & enable Bluetooth to calibrate"
                                }
                            }
                            onDispose {
                                AirDropBleScanner.stopCalibration(context)
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = "Close-distance Share Sheet prompt (BLE)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgStrong,
                                )
                                Text(
                                    text = "Triggers only when a close Apple device opens Share (2-stage verification, pocket & lockscreen guarded).",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.fgMuted,
                                )
                            }
                            Switch(
                                checked = bleAutoWake,
                                onCheckedChange = { enabled ->
                                    bleAutoWake = enabled
                                    if (!enabled) calibrating = false
                                    val armed = AirDropBleScanner.setEnabled(context, enabled)
                                    feedback = when {
                                        !enabled -> "Close-distance Share Sheet prompt disabled"
                                        armed -> "Close-distance Share Sheet prompt enabled"
                                        else -> "Saved (grant Nearby devices / enable Bluetooth)"
                                    }
                                },
                            )
                        }

                        if (bleAutoWake) {
                            HorizontalDivider(color = palette.border, thickness = 1.dp)

                            // Close-distance presets + Live Calibration
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "Trigger distance (${closeRssiDbm} dBm)",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.fgMuted,
                                    )
                                    TextButton(
                                        onClick = { calibrating = !calibrating },
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    ) {
                                        Text(
                                            text = if (calibrating) "Stop calibration" else "Calibrate live",
                                            fontSize = 12.sp,
                                            color = palette.blue,
                                        )
                                    }
                                }

                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    listOf(
                                        AppleContinuityAirDrop.PRESET_TOUCH_RSSI_DBM to "Touch (-52 dBm)",
                                        AppleContinuityAirDrop.PRESET_CLOSE_RSSI_DBM to "Close (-60 dBm)",
                                        AppleContinuityAirDrop.PRESET_NEARBY_RSSI_DBM to "Nearby (-70 dBm)",
                                    ).forEach { (dbm, label) ->
                                        FilterChip(
                                            selected = closeRssiDbm == dbm,
                                            onClick = {
                                                closeRssiDbm = dbm
                                                AirDropBleScanner.setCloseThresholdDbm(context, dbm)
                                            },
                                            label = { Text(label, fontSize = 12.sp) },
                                        )
                                    }
                                }

                                if (calibrating) {
                                    Surface(
                                        modifier = Modifier.fillMaxWidth(),
                                        shape = RoundedCornerShape(12.dp),
                                        color = palette.surfaceHover,
                                        border = BorderStroke(1.dp, palette.blue),
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(12.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = "Open Share on your iPhone/Mac at the distance you want to trigger.",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = palette.fgStrong,
                                            )
                                            val r = calReading
                                            if (r == null) {
                                                Text(
                                                    text = "Listening for Apple AirDrop (0x05) packets\u2026",
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 11.5.sp,
                                                    color = palette.fgMuted,
                                                )
                                            } else {
                                                val tag = if (r.hasShareSheetHash) "Share Sheet active" else "Ambient (no hash)"
                                                Text(
                                                    text = "${r.rssi} dBm  ·  ${r.packetCount} pkts  ·  $tag",
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = 12.sp,
                                                    color = if (r.hasShareSheetHash) palette.green else palette.amber,
                                                )
                                                val suggested = (r.rssi - 3).coerceIn(-80, -35)
                                                FilledTonalButton(
                                                    onClick = {
                                                        closeRssiDbm = suggested
                                                        AirDropBleScanner.setCloseThresholdDbm(context, suggested)
                                                        calibrating = false
                                                        feedback = "Trigger threshold set to $suggested dBm"
                                                    },
                                                    modifier = Modifier.fillMaxWidth(),
                                                ) {
                                                    Text("Use this distance ($suggested dBm)")
                                                }
                                            }
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                        Text(
                                            text = "Apple Share Sheet signature only",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.fgStrong,
                                        )
                                        Text(
                                            text = "Require active Share Sheet hashes (ignores ambient/background BLE beacons).",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.fgMuted,
                                        )
                                    }
                                    Switch(
                                        checked = requireShareHash,
                                        onCheckedChange = {
                                            requireShareHash = it
                                            AirDropBleScanner.setRequireShareSheetHash(context, it)
                                        },
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                        Text(
                                            text = "Only prompt when unlocked",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.fgStrong,
                                        )
                                        Text(
                                            text = "Suppress prompts while the screen is off or locked.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.fgMuted,
                                        )
                                    }
                                    Switch(
                                        checked = onlyWhenUnlocked,
                                        onCheckedChange = {
                                            onlyWhenUnlocked = it
                                            AirDropBleScanner.setOnlyWhenUnlocked(context, it)
                                        },
                                    )
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                        Text(
                                            text = "Ultra-close instant receive (\u2265 -48 dBm)",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = palette.fgStrong,
                                        )
                                        Text(
                                            text = "Auto-enable AirDrop for 90 s without tapping when held right next to the sender.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = palette.fgMuted,
                                        )
                                    }
                                    Switch(
                                        checked = ultraCloseAuto,
                                        onCheckedChange = {
                                            ultraCloseAuto = it
                                            AirDropBleScanner.setUltraCloseAutoEnabled(context, it)
                                        },
                                    )
                                }
                            }
                        }

                        if (configDirty) {
                            Button(
                                onClick = {
                                    scope.launch {
                                        busy = true
                                        applyState(
                                            AirDropController.setConfig(
                                                deviceName = nameInput,
                                                downloadDir = "/sdcard/Download/AirDrop",
                                                channel = channelInput,
                                                autoStart = autoStartInput,
                                                wifiOffAuto = wifiOffInput,
                                                xiaomiShareSync = xiaomiShareSyncInput,
                                                context = context,
                                            ),
                                            syncInputs = false,
                                        )
                                        configDirty = false
                                        feedback = "Configuration saved"
                                        busy = false
                                    }
                                },
                                enabled = !busy,
                                modifier = Modifier.fillMaxWidth(),
                                shape = MaterialTheme.shapes.medium,
                            ) {
                                Text("Save")
                            }
                        }
                    }
                }
            }

            // Dedicated Xiaomi Share Integration section (opt-in, OFF by default)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionHeader("XIAOMI SHARE INTEGRATION")
                OrbCard {
                    var useNativeXiaomiShare by remember { mutableStateOf(AirDropBleScanner.isUseNativeXiaomiShare(context)) }
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = "Native HyperOS Xiaomi Share (Dual Mode)",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = palette.fgStrong,
                                )
                                Text(
                                    text = "Enables \"Send to Apple devices\" in HyperOS Gallery and background receive via Control Center Everyone (10 min). Enable AirDrop in LSPosed (com.miui.mishare.connectivity) for 5 GHz Wi-Fi coexistence.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = palette.fgMuted,
                                )
                            }
                            Switch(
                                checked = state.xosEnabled,
                                enabled = !busy && state.moduleInstalled && state.rootAvailable,
                                onCheckedChange = { enable ->
                                    scope.launch {
                                        busy = true
                                        feedback = if (enable) "Starting Xiaomi Share bridge…" else "Stopping Xiaomi Share bridge…"
                                        val next = AirDropController.setNativeXiaomiShare(enable, context)
                                        applyState(next, syncInputs = false)
                                        feedback = when {
                                            next.lastError.isNotBlank() -> next.lastError
                                            next.xosEnabled -> "Native Xiaomi Share enabled"
                                            else -> "Native Xiaomi Share disabled"
                                        }
                                        busy = false
                                    }
                                },
                            )
                        }

                        if (state.xosEnabled) {
                            val halText = if (state.xosServiceReady) "HAL ready" else "HAL starting…"
                            val sysctlText = if (state.wonderSysctl) "wonder_enable=1" else "sysctl pending"
                            val sessionText = if (state.xosActive) "xos0 active" else "standby"
                            Text(
                                text = "$halText  ·  $sysctlText  ·  $sessionText",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (state.xosServiceReady) palette.green else palette.fgMuted,
                            )

                            HorizontalDivider(color = palette.border)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text(
                                        text = "Use Native Xiaomi Share on BLE wake",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.fgStrong,
                                    )
                                    Text(
                                        text = "Arms HyperOS Xiaomi Share (Everyone 10 min) instead of the companion receiver when a close Apple device is detected.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.fgMuted,
                                    )
                                }
                                Switch(
                                    checked = useNativeXiaomiShare,
                                    onCheckedChange = {
                                        useNativeXiaomiShare = it
                                        AirDropBleScanner.setUseNativeXiaomiShare(context, it)
                                    },
                                )
                            }
                        } else {
                            HorizontalDivider(color = palette.border)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                    Text(
                                        text = "Sync with Xiaomi Share Control Center toggle",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = palette.fgStrong,
                                    )
                                    Text(
                                        text = "Turns the companion AirDrop receiver on (10 min Everyone) when you enable Xiaomi Share in Control Center (no LSPosed needed).",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = palette.fgMuted,
                                    )
                                }
                                Switch(
                                    checked = xiaomiShareSyncInput,
                                    enabled = !busy,
                                    onCheckedChange = { sync ->
                                        xiaomiShareSyncInput = sync
                                        scope.launch {
                                            busy = true
                                            applyState(
                                                AirDropController.setConfig(
                                                    deviceName = nameInput,
                                                    downloadDir = "/sdcard/Download/AirDrop",
                                                    channel = channelInput,
                                                    autoStart = autoStartInput,
                                                    wifiOffAuto = wifiOffInput,
                                                    xiaomiShareSync = sync,
                                                    context = context,
                                                ),
                                                syncInputs = false,
                                            )
                                            feedback = if (sync) "Xiaomi Share toggle sync enabled" else "Xiaomi Share toggle sync disabled"
                                            busy = false
                                        }
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Quick Actions
            OutlinedButton(
                onClick = {
                    scope.launch {
                        busy = true
                        feedback = "Reloading driver…"
                        applyState(AirDropController.loadDriver(force = true), syncInputs = false)
                        feedback = if (state.driverLoaded) "Driver reloaded" else state.lastError
                        busy = false
                    }
                },
                enabled = !busy && state.moduleInstalled,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, palette.border),
            ) {
                Icon(Icons.Rounded.Memory, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Reload Driver", fontSize = 13.sp)
            }

            FilledTonalButton(
                onClick = {
                    scope.launch {
                        busy = true
                        feedback = "Restarting AirDrop…"
                        applyState(AirDropController.restart(context = context), syncInputs = false)
                        feedback = if (state.lastError.isBlank()) "AirDrop restarted" else state.lastError
                        busy = false
                    }
                },
                enabled = !busy && state.moduleInstalled && state.rootAvailable,
                modifier = Modifier.fillMaxWidth().height(44.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Restart AirDrop", fontSize = 14.sp)
            }

            }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    val palette = LocalOrbPalette.current
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = palette.fgSubtle,
    )
}

/** Thumbnails of the most recent received files; tap one to open it. */
@Composable
private fun ReceivedStrip(refreshKey: String) {
    val context = LocalContext.current
    val palette = LocalOrbPalette.current
    val scope = rememberCoroutineScope()
    var items by remember { mutableStateOf(ReceivedItems.load()) }
    LaunchedEffect(refreshKey) {
        // The daemon records a transfer a moment before the notification; read again shortly after.
        items = ReceivedItems.load()
        delay(2500)
        items = ReceivedItems.load()
    }
    if (items.isEmpty()) return
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        items.forEach { item ->
            val bmp by produceState<android.graphics.Bitmap?>(null, item.path, item.size) {
                value = ReceivedItems.thumbnail(context, item)
            }
            Column(
                modifier = Modifier.width(84.dp).clickable {
                    scope.launch {
                        val ok = AirDropController.openSaved(item.path, share = false)
                        if (!ok) Toast.makeText(context, "Couldn\u2019t open ${item.name}", Toast.LENGTH_SHORT).show()
                    }
                },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    modifier = Modifier.size(84.dp).clip(RoundedCornerShape(14.dp)).background(palette.fgMuted.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center,
                ) {
                    val b = bmp
                    if (b != null) {
                        androidx.compose.foundation.Image(
                            bitmap = b.asImageBitmap(),
                            contentDescription = item.name,
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Text(
                            text = item.name.substringAfterLast('.', "?").uppercase().take(4),
                            style = MaterialTheme.typography.labelLarge,
                            color = palette.fgMuted,
                        )
                    }
                }
                Text(item.name, style = MaterialTheme.typography.labelSmall, color = palette.fgStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(AirDropFolders.friendly(item.dir), style = MaterialTheme.typography.labelSmall, color = palette.fgMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun OrbCard(
    borderColor: Color? = null,
    padding: androidx.compose.ui.unit.Dp = 16.dp,
    content: @Composable () -> Unit,
) {
    val palette = LocalOrbPalette.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        color = palette.surface,
        border = BorderStroke(1.dp, borderColor ?: palette.border),
    ) {
        Box(modifier = Modifier.padding(padding)) {
            content()
        }
    }
}

@Composable
private fun StatusChip(text: String, dotColor: Color) {
    val palette = LocalOrbPalette.current
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(palette.surfaceHover)
            .border(1.dp, palette.border, RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = text,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            color = palette.fgMuted,
        )
    }
}

@Composable
private fun DebugPanel(
    state: AirDropState,
    logsText: String,
    onRefresh: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    val context = LocalContext.current

    fun report(): String = buildString {
        appendLine("AirDrop debug report")
        appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} android=${Build.VERSION.RELEASE} sdk=${Build.VERSION.SDK_INT}")
        appendLine("kernel=${System.getProperty("os.version").orEmpty()}")
        appendLine("module=${state.moduleInstalled} root=${state.rootAvailable} driver_loaded=${state.driverLoaded} awdl=${state.awdlEnabled}")
        appendLine("mode=${state.mode.wire} channel=${state.channel} freq=${state.freq} peers=${state.peers.size}")
        if (state.lastError.isNotBlank()) appendLine("last_error=${state.lastError}")
        if (state.awdlStatus.isNotBlank()) appendLine("awdl_status=${state.awdlStatus}")
        appendLine()
        // Keep the share intent well under the binder limit: newest lines matter most.
        append(if (logsText.length > 150_000) logsText.takeLast(150_000) else logsText)
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri ->
        if (uri != null) {
            val ok = runCatching {
                context.contentResolver.openOutputStream(uri)?.use { it.write(report().toByteArray()) }
            }.isSuccess
            Toast.makeText(context, if (ok) "Log saved" else "Couldn't save the log", Toast.LENGTH_SHORT).show()
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "Showing the last 30 minutes",
            style = MaterialTheme.typography.labelMedium,
            color = palette.fgMuted,
        )
        OutlinedButton(
            onClick = {
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                exportLauncher.launch("airdrop-log-$stamp.txt")
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text("Export log to .txt")
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(onClick = onRefresh, modifier = Modifier.weight(1f)) {
                Icon(Icons.Rounded.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Refresh")
            }
            OutlinedButton(
                onClick = {
                    val cm = context.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("AirDrop logs", report()))
                    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Copy")
            }
            Button(
                onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "AirDrop debug logs")
                        putExtra(Intent.EXTRA_TEXT, report())
                    }
                    runCatching { context.startActivity(Intent.createChooser(send, "Share logs")) }
                },
                modifier = Modifier.weight(1f),
            ) {
                Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Share")
            }
        }

        if (state.awdlStatus.isNotBlank()) {
            Text(
                text = state.awdlStatus,
                fontFamily = FontFamily.Monospace,
                style = MaterialTheme.typography.labelSmall,
                color = palette.green,
            )
        }

        OrbCard(padding = 12.dp) {
            SelectionContainer {
                Text(
                    text = logsText.ifBlank { "No logs yet." },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = palette.fgMuted,
                )
            }
        }
    }
}
