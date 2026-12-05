package com.th0rgal.razrairdrop

import android.content.Intent
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.th0rgal.razrairdrop.ui.theme.LocalOrbPalette
import com.th0rgal.razrairdrop.ui.theme.RazrAirDropTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private sealed interface SharePayload {
    data class Files(val uris: List<Uri>, val displayNames: List<String>) : SharePayload
    data class Link(val url: String) : SharePayload
    data object Empty : SharePayload
}

/** Transfer state for a single peer cell in the AirDrop grid. */
private enum class PeerState { IDLE, SENDING, SENT, FAILED }

class ShareActivity : ComponentActivity() {

    /** Set to null once AirDropTransferService has taken ownership (so onDestroy doesn't double-delete). */
    private var stagingDir: File? = null
    /** True while a service-owned transfer is in-flight (don't clean up on destroy). */
    private var transferHandedOff = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        val payload = extractPayload(intent)
        AirDropBleWake.setShareActive(this, true)
        AirDropController.readCachedState()?.let { state ->
            AirDropBleWake.setDiscoverableActive(this, state.discoverable)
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

            val dynamicColor = remember {
                getSharedPreferences("ui_prefs", MODE_PRIVATE).getBoolean("dynamic_color", true)
            }
            val uiScale = remember {
                getSharedPreferences("ui_prefs", MODE_PRIVATE).getFloat("ui_scale", com.th0rgal.razrairdrop.ui.theme.DEFAULT_UI_SCALE)
            }
            RazrAirDropTheme(darkTheme = useDark, dynamicColor = dynamicColor, uiScale = uiScale) {
                ShareSheetScreen(
                    payload = payload,
                    stageFiles = { uris -> stageContentUris(uris) },
                    onHandOffToService = { peer, filePaths, url ->
                        transferHandedOff = true
                        val dir = stagingDir   // service takes ownership
                        stagingDir = null
                        if (filePaths != null) {
                            AirDropTransferService.startSend(this, peer, filePaths, dir)
                        } else if (url != null) {
                            AirDropTransferService.startSendUrl(this, peer, url, dir)
                        }
                    },
                    onDismiss = { finish() },
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        AirDropController.readCachedState()?.let { state ->
            AirDropBleWake.setDiscoverableActive(this, state.discoverable)
        }
        AirDropBleWake.setShareActive(this, false)
        if (!transferHandedOff) {
            // Service hasn't taken over — clean up ourselves
            val dirToClean = stagingDir
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { dirToClean?.deleteRecursively() }
                AirDropController.releaseRadio()
            }
        }
    }

    private fun extractPayload(intent: Intent?): SharePayload {
        if (intent == null) return SharePayload.Empty
        return when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = getParcelableUri(intent, Intent.EXTRA_STREAM)
                if (streamUri != null) {
                    SharePayload.Files(listOf(streamUri), listOf(queryDisplayName(streamUri)))
                } else {
                    val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
                    if (text.startsWith("http://") || text.startsWith("https://")) {
                        SharePayload.Link(text)
                    } else if (text.isNotBlank()) {
                        // Stage plain text snippet as a .txt file
                        val dir = File(cacheDir, "share-${System.currentTimeMillis()}").apply { mkdirs() }
                        stagingDir = dir
                        val txtFile = File(dir, "shared-note.txt").apply { writeText(text) }
                        SharePayload.Files(listOf(Uri.fromFile(txtFile)), listOf("shared-note.txt"))
                    } else {
                        SharePayload.Empty
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = getParcelableUriList(intent, Intent.EXTRA_STREAM)
                if (uris.isNotEmpty()) {
                    SharePayload.Files(uris, uris.map { queryDisplayName(it) })
                } else {
                    SharePayload.Empty
                }
            }
            else -> SharePayload.Empty
        }
    }

    @Suppress("DEPRECATION")
    private fun getParcelableUri(intent: Intent, key: String): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(key, Uri::class.java)
        } else {
            intent.getParcelableExtra(key)
        }

    @Suppress("DEPRECATION")
    private fun getParcelableUriList(intent: Intent, key: String): List<Uri> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(key, Uri::class.java).orEmpty()
        } else {
            intent.getParcelableArrayListExtra<Uri>(key).orEmpty()
        }

    private fun queryDisplayName(uri: Uri): String {
        if (uri.scheme == "file") {
            return uri.lastPathSegment ?: "file"
        }
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        val name = c.getString(idx)
                        if (!name.isNullOrBlank()) return name
                    }
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { "shared-file" } ?: "shared-file"
    }

    private suspend fun stageContentUris(uris: List<Uri>): List<String> = withContext(Dispatchers.IO) {
        val dir = File(cacheDir, "airdrop-stage-${System.currentTimeMillis()}").apply { mkdirs() }
        stagingDir = dir
        val usedNames = hashSetOf<String>()
        buildList {
            for (uri in uris) {
                if (uri.scheme == "file" && uri.path != null) {
                    add(uri.path!!)
                    continue
                }
                val rawName = queryDisplayName(uri)
                    .replace(Regex("[/\\\\\u0000]"), "_")
                    .ifBlank { "file" }
                var safeName = rawName
                var n = 2
                while (!usedNames.add(safeName)) {
                    val dot = rawName.lastIndexOf('.')
                    safeName = if (dot > 0) {
                        "${rawName.substring(0, dot)}_$n${rawName.substring(dot)}"
                    } else {
                        "${rawName}_$n"
                    }
                    n++
                }
                val outFile = File(dir, safeName)
                contentResolver.openInputStream(uri)?.use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
                if (outFile.exists()) {
                    add(outFile.absolutePath)
                }
            }
        }
    }
}

@Composable
private fun ShareSheetScreen(
    payload: SharePayload,
    stageFiles: suspend (List<Uri>) -> List<String>,
    onHandOffToService: (peer: AirDropPeer, filePaths: List<String>?, url: String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val palette = LocalOrbPalette.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var peers by remember { mutableStateOf<List<AirDropPeer>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var statusMessage by remember { mutableStateOf("Starting AWDL radio & scanning\u2026") }

    // Per-peer send state
    var peerStates by remember { mutableStateOf<Map<String, PeerState>>(emptyMap()) }
    // Set to true once any transfer was handed off (so we can auto-dismiss)
    var transferStarted by remember { mutableStateOf(false) }

    fun scanPeers() {
        scope.launch {
            scanning = true
            statusMessage = "Scanning for nearby AirDrop devices\u2026"
            val state = AirDropController.ensureRadio()
            AirDropBleWake.setDiscoverableActive(context, state.discoverable)
            if (!state.moduleInstalled || !state.rootAvailable) {
                statusMessage = state.lastError.ifBlank { "AirDrop backend unavailable" }
                scanning = false
                return@launch
            }
            val (found, err) = AirDropController.browse(5)
            peers = found
            peerStates = found.associate { it.id to PeerState.IDLE }
            statusMessage = when {
                err != null -> err
                found.isEmpty() -> "No receivers found yet. Ensure AirDrop is set to Everyone on the receiving device."
                else -> "Tap a device to send"
            }
            scanning = false
        }
    }

    LaunchedEffect(Unit) {
        if (payload is SharePayload.Empty) {
            scanning = false
            statusMessage = "Nothing shareable in intent"
        } else {
            scanPeers()
        }
    }

    // Auto-dismiss once we've handed off to the service
    LaunchedEffect(transferStarted) {
        if (transferStarted) {
            kotlinx.coroutines.delay(600)
            onDismiss()
        }
    }

    val payloadSummary = when (payload) {
        is SharePayload.Files -> if (payload.displayNames.size == 1) {
            payload.displayNames.first()
        } else {
            "${payload.displayNames.size} files (${payload.displayNames.first()} + ${payload.displayNames.size - 1} more)"
        }
        is SharePayload.Link -> payload.url
        SharePayload.Empty -> "No content"
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = false, onClick = {})
                .navigationBarsPadding(),
            shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
            color = palette.surface,
            border = BorderStroke(1.dp, palette.border),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 12.dp, bottom = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                // Drag handle
                Box(
                    modifier = Modifier
                        .size(width = 36.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(palette.border),
                )

                Spacer(Modifier.height(14.dp))

                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "AirDrop",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = palette.fgStrong,
                        )
                        Text(
                            text = payloadSummary,
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.fgMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "Close", tint = palette.fgMuted)
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Status line
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (scanning) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = palette.blue,
                        )
                    }
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.fgMuted,
                        modifier = Modifier.weight(1f),
                    )
                    if (!scanning && payload !is SharePayload.Empty) {
                        TextButton(
                            onClick = { scanPeers() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        ) {
                            Text("Rescan", color = palette.blue, fontSize = 12.sp)
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                // ── Apple AirDrop-style circular peer grid ──────────────────
                if (scanning && peers.isEmpty()) {
                    // Pulsing radar ring while scanning
                    ScanningPlaceholder(palette = palette)
                } else if (peers.isEmpty()) {
                    Text(
                        text = "No devices found",
                        style = MaterialTheme.typography.bodyMedium,
                        color = palette.fgSubtle,
                        modifier = Modifier.padding(vertical = 32.dp),
                    )
                } else {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(20.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        items(peers, key = { it.id }) { peer ->
                            val state = peerStates[peer.id] ?: PeerState.IDLE
                            val canTap = !scanning && peerStates.values.none {
                                it == PeerState.SENDING
                            } && state == PeerState.IDLE && payload !is SharePayload.Empty

                            AirDropPeerCell(
                                peer = peer,
                                state = state,
                                clickable = canTap,
                                palette = palette,
                                onClick = {
                                    scope.launch {
                                        peerStates = peerStates + (peer.id to PeerState.SENDING)
                                        statusMessage = "Sending to ${peer.displayTitle}\u2026"

                                        // Stage files, then hand off immediately to the service
                                        val filePaths: List<String>?
                                        val url: String?
                                        when (payload) {
                                            is SharePayload.Files -> {
                                                filePaths = stageFiles(payload.uris)
                                                url = null
                                            }
                                            is SharePayload.Link -> {
                                                filePaths = null
                                                url = payload.url
                                            }
                                            SharePayload.Empty -> {
                                                filePaths = null
                                                url = null
                                            }
                                        }
                                        onHandOffToService(peer, filePaths, url)
                                        peerStates = peerStates + (peer.id to PeerState.SENDING)
                                        statusMessage = "Sending to ${peer.displayTitle}\u2026 (see notification)"
                                        transferStarted = true
                                    }
                                },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/** Circular peer avatar cell — the core Apple AirDrop visual. */
@Composable
private fun AirDropPeerCell(
    peer: AirDropPeer,
    state: PeerState,
    clickable: Boolean,
    palette: com.th0rgal.razrairdrop.ui.theme.OrbPalette,
    onClick: () -> Unit,
    avatarSize: Dp = 68.dp,
) {
    val ringColor = when (state) {
        PeerState.SENDING -> palette.blue
        PeerState.SENT -> palette.green
        PeerState.FAILED -> palette.red
        PeerState.IDLE -> Color.Transparent
    }

    // Animated indeterminate ring sweep while SENDING
    val infiniteTransition = rememberInfiniteTransition(label = "ring")
    val sweepAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sweep",
    )

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .width(avatarSize + 16.dp)
            .clickable(enabled = clickable, onClick = onClick),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(avatarSize + 6.dp),  // extra room for ring
        ) {
            // Progress ring (drawn via Canvas for precise arc)
            if (state != PeerState.IDLE) {
                androidx.compose.foundation.Canvas(
                    modifier = Modifier.matchParentSize()
                ) {
                    val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                    val diameter = size.minDimension - stroke.width
                    val topLeft = androidx.compose.ui.geometry.Offset(
                        (size.width - diameter) / 2f,
                        (size.height - diameter) / 2f,
                    )
                    val arcSize = androidx.compose.ui.geometry.Size(diameter, diameter)
                    when (state) {
                        PeerState.SENDING -> {
                            // Animated indeterminate arc
                            drawArc(
                                color = ringColor,
                                startAngle = sweepAngle,
                                sweepAngle = 240f,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = stroke,
                            )
                        }
                        else -> {
                            // Full ring for SENT / FAILED
                            drawArc(
                                color = ringColor,
                                startAngle = -90f,
                                sweepAngle = 360f,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = stroke,
                            )
                        }
                    }
                }
            }

            // Avatar circle
            Box(
                modifier = Modifier
                    .size(avatarSize)
                    .clip(CircleShape)
                    .background(
                        when (state) {
                            PeerState.SENT -> palette.green.copy(alpha = 0.12f)
                            PeerState.FAILED -> palette.red.copy(alpha = 0.12f)
                            else -> palette.surfaceHover
                        }
                    ),
                contentAlignment = Alignment.Center,
            ) {
                when (state) {
                    PeerState.SENDING -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(28.dp),
                            strokeWidth = 2.5.dp,
                            color = palette.blue,
                        )
                    }
                    PeerState.SENT -> {
                        Icon(
                            imageVector = Icons.Rounded.CheckCircle,
                            contentDescription = "Sent",
                            tint = palette.green,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                    PeerState.FAILED -> {
                        Icon(
                            imageVector = Icons.Rounded.Error,
                            contentDescription = "Failed",
                            tint = palette.red,
                            modifier = Modifier.size(32.dp),
                        )
                    }
                    PeerState.IDLE -> {
                        Icon(
                            imageVector = peer.kind.toIcon(),
                            contentDescription = peer.displayTitle,
                            tint = if (peer.discoveredViaAirDrop) palette.green else palette.fgStrong,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                }
            }
        }

        // Device name (bold) + signal caption
        Text(
            text = peer.displayTitle,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = palette.fgStrong,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )

        val caption = when (state) {
            PeerState.SENDING -> "Sending\u2026"
            PeerState.SENT -> "Sent"
            PeerState.FAILED -> "Failed"
            PeerState.IDLE -> peer.displaySubtitle.ifBlank {
                if (peer.discoveredViaAirDrop) "AirDrop" else "AWDL"
            }
        }
        if (caption.isNotBlank()) {
            Text(
                text = caption,
                style = MaterialTheme.typography.labelSmall,
                color = when (state) {
                    PeerState.SENT -> palette.green
                    PeerState.FAILED -> palette.red
                    else -> palette.fgSubtle
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Pulsing radar animation shown while scanning with no peers yet. */
@Composable
private fun ScanningPlaceholder(palette: com.th0rgal.razrairdrop.ui.theme.OrbPalette) {
    val infiniteTransition = rememberInfiniteTransition(label = "radar")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse",
    )
    Box(
        modifier = Modifier
            .padding(vertical = 24.dp)
            .size(68.dp),
        contentAlignment = Alignment.Center,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(68.dp),
            strokeWidth = 2.dp,
            color = palette.blue.copy(alpha = pulse),
        )
        Icon(
            imageVector = Icons.Rounded.Radar,
            contentDescription = null,
            tint = palette.blue.copy(alpha = pulse),
            modifier = Modifier.size(28.dp),
        )
    }
}

private fun DeviceKind.toIcon(): ImageVector = when (this) {
    DeviceKind.PHONE -> Icons.Rounded.Smartphone
    DeviceKind.LAPTOP -> Icons.Rounded.LaptopMac
    DeviceKind.TABLET -> Icons.Rounded.TabletMac
    DeviceKind.OTHER -> Icons.Rounded.Devices
}
