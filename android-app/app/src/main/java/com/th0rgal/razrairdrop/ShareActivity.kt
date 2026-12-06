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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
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
import com.th0rgal.razrairdrop.ui.theme.AirDropTheme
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
            AirDropTheme(darkTheme = useDark, dynamicColor = dynamicColor, uiScale = uiScale) {
                ShareSheetScreen(
                    payload = payload,
                    stageFiles = { uris -> stageContentUris(uris) },
                    onHandOffToService = { peer, filePaths, url, thumbPath, convertMotionPhotos ->
                        transferHandedOff = true
                        val dir = stagingDir   // service takes ownership
                        stagingDir = null
                        if (filePaths != null) {
                            AirDropTransferService.startSend(this, peer, filePaths, dir, thumbPath, convertMotionPhotos)
                        } else if (url != null) {
                            AirDropTransferService.startSendUrl(this, peer, url, dir, thumbPath)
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
    onHandOffToService: (
        peer: AirDropPeer,
        filePaths: List<String>?,
        url: String?,
        thumbPath: String?,
        convertMotionPhotos: Boolean?,
    ) -> Unit,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var peers by remember { mutableStateOf<List<AirDropPeer>>(emptyList()) }
    var scanning by remember { mutableStateOf(true) }
    var statusMessage by remember { mutableStateOf("Looking for devices\u2026") }
    var peerStates by remember { mutableStateOf<Map<String, PeerState>>(emptyMap()) }
    var transferStarted by remember { mutableStateOf(false) }
    var showHidden by remember { mutableStateOf(false) }
    var motionPhotoCount by remember { mutableIntStateOf(0) }
    var sendAsLivePhoto by remember { mutableStateOf(LivePhotoEncoder.isEnabled(context)) }

    LaunchedEffect(payload) {
        if (payload is SharePayload.Files) {
            motionPhotoCount = withContext(Dispatchers.IO) {
                LivePhotoEncoder.countMotionPhotos(context, payload.uris)
            }
        }
    }

    fun scanPeers() {
        scope.launch {
            scanning = true
            statusMessage = "Looking for devices\u2026"
            val state = AirDropController.ensureRadio()
            AirDropBleWake.setDiscoverableActive(context, state.discoverable)
            if (!state.moduleInstalled || !state.rootAvailable) {
                statusMessage = state.lastError.ifBlank { "AirDrop backend unavailable" }
                scanning = false
                return@launch
            }
            // Discovery is bursty (AWDL availability windows): scan up to three times, stop at the
            // first sendable device, and never drop a device found in an earlier round.
            var merged = linkedMapOf<String, AirDropPeer>()
            var lastErr: String? = null
            for (round in 1..3) {
                val secs = if (round == 1) 6 else 8
                val (found, err) = AirDropController.browse(secs)
                lastErr = err
                found.forEach { merged[it.id] = it }
                peers = merged.values.toList()
                peerStates = merged.keys.associateWith { PeerState.IDLE }
                if (merged.values.any { it.discoveredViaAirDrop }) break
                if (err != null && round == 1 && err.contains("Root", ignoreCase = true)) break
                statusMessage = "Still looking\u2026"
            }
            val sendable = merged.values.count { it.discoveredViaAirDrop }
            statusMessage = when {
                sendable == 0 && lastErr != null -> lastErr!!
                sendable == 0 -> "No devices yet"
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

    LaunchedEffect(transferStarted) {
        if (transferStarted) {
            kotlinx.coroutines.delay(600)
            onDismiss()
        }
    }

    val sendable = peers.filter { it.discoveredViaAirDrop }
    val hidden = peers.filter { !it.discoveredViaAirDrop }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.32f))
            .clickable(onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
                .clickable(enabled = false, onClick = {}),
            shape = RoundedCornerShape(32.dp),
            color = cs.surfaceContainerHigh,
            tonalElevation = 0.dp,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 18.dp),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .size(width = 36.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(cs.outlineVariant),
                )
                Spacer(Modifier.height(14.dp))

                ShareHeader(payload = payload, onDismiss = onDismiss)

                if (motionPhotoCount > 0) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        onClick = { sendAsLivePhoto = !sendAsLivePhoto },
                        shape = RoundedCornerShape(18.dp),
                        color = cs.surfaceContainerHighest,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.MotionPhotosOn,
                                    contentDescription = null,
                                    tint = if (sendAsLivePhoto) cs.primary else cs.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = if (motionPhotoCount == 1) {
                                        "Send as Live Photo"
                                    } else {
                                        "Send $motionPhotoCount as Live Photos"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = cs.onSurface,
                                )
                            }
                            Switch(
                                checked = sendAsLivePhoto,
                                onCheckedChange = { sendAsLivePhoto = it },
                            )
                        }
                    }
                }

                Spacer(Modifier.height(16.dp))

                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = statusMessage,
                        style = MaterialTheme.typography.bodyMedium,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier.weight(1f).padding(end = 8.dp),
                    )
                    if (payload !is SharePayload.Empty) {
                        FilledTonalButton(
                            onClick = { scanPeers() },
                            enabled = !scanning,
                            shape = RoundedCornerShape(18.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                        ) { Text("Rescan", fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold) }
                    }
                }

                Spacer(Modifier.height(10.dp))

                if (sendable.isEmpty()) {
                    EmptyDevices(scanning = scanning)
                } else {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 340.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        sendable.forEach { peer ->
                            val st = peerStates[peer.id] ?: PeerState.IDLE
                            val canTap = !scanning &&
                                peerStates.values.none { it == PeerState.SENDING } &&
                                st == PeerState.IDLE && payload !is SharePayload.Empty
                            DeviceCard(
                                peer = peer,
                                selected = st == PeerState.SENDING,
                                enabled = canTap,
                                onClick = {
                                    scope.launch {
                                        peerStates = peerStates + (peer.id to PeerState.SENDING)
                                        statusMessage = "Sending\u2026"
                                        val filePaths: List<String>?
                                        val url: String?
                                        when (payload) {
                                            is SharePayload.Files -> { filePaths = stageFiles(payload.uris); url = null }
                                            is SharePayload.Link -> { filePaths = null; url = payload.url }
                                            SharePayload.Empty -> { filePaths = null; url = null }
                                        }
                                        val thumbPath = withContext(Dispatchers.IO) { makeThumbFile(context, payload) }
                                        val liveOpt = if (motionPhotoCount > 0) sendAsLivePhoto else null
                                        onHandOffToService(peer, filePaths, url, thumbPath, liveOpt)
                                        transferStarted = true
                                    }
                                },
                            )
                        }
                    }
                }

                if (hidden.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        onClick = { showHidden = !showHidden },
                        shape = RoundedCornerShape(20.dp),
                        color = cs.secondaryContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = if (hidden.size == 1) "1 hidden device" else "${hidden.size} hidden devices",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSecondaryContainer,
                            )
                            Icon(
                                imageVector = if (showHidden) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                                contentDescription = null,
                                tint = cs.onSecondaryContainer,
                            )
                        }
                    }
                    if (showHidden) {
                        Spacer(Modifier.height(8.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            hidden.forEach { HiddenDeviceCard(it) }
                        }
                    }
                }
            }
        }
    }
}

/** Small PNG thumbnail of the first shared image/video, used as the notification's large icon. */
private fun makeThumbFile(context: android.content.Context, payload: SharePayload): String? {
    val uri = (payload as? SharePayload.Files)?.uris?.firstOrNull() ?: return null
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
    return runCatching {
        val mime = context.contentResolver.getType(uri).orEmpty()
        if (!(mime.startsWith("image/") || mime.startsWith("video/"))) return null
        val bmp = context.contentResolver.loadThumbnail(uri, android.util.Size(256, 256), null)
        val f = File(context.cacheDir, "notif-thumb-${System.currentTimeMillis()}.png")
        f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 90, it) }
        f.absolutePath
    }.getOrNull()
}

private fun middleEllipsize(name: String, max: Int = 32): String {
    if (name.length <= max) return name
    val tail = 12
    return name.take(max - tail - 1) + "\u2026" + name.takeLast(tail)
}

@Composable
private fun ShareHeader(payload: SharePayload, onDismiss: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val context = LocalContext.current
    val firstUri = (payload as? SharePayload.Files)?.uris?.firstOrNull()

    val thumb by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, firstUri) {
        value = if (firstUri == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) null else
            withContext(Dispatchers.IO) {
                runCatching {
                    val mime = context.contentResolver.getType(firstUri).orEmpty()
                    if (mime.startsWith("image/") || mime.startsWith("video/")) {
                        context.contentResolver
                            .loadThumbnail(firstUri, android.util.Size(256, 256), null)
                            .asImageBitmap()
                    } else null
                }.getOrNull()
            }
    }
    val sizeText by produceState("", payload) {
        value = withContext(Dispatchers.IO) {
            if (payload !is SharePayload.Files) "" else {
                var total = 0L
                payload.uris.forEach { u ->
                    total += runCatching {
                        if (u.scheme == "file") File(u.path ?: "").length() else
                            context.contentResolver.query(u, arrayOf(OpenableColumns.SIZE), null, null, null)
                                ?.use { c -> if (c.moveToFirst()) c.getLong(0) else 0L } ?: 0L
                    }.getOrDefault(0L)
                }
                if (total <= 0L) "" else android.text.format.Formatter.formatShortFileSize(context, total)
            }
        }
    }

    val title = when (payload) {
        is SharePayload.Files ->
            if (payload.displayNames.size == 1) middleEllipsize(payload.displayNames.first())
            else "${payload.displayNames.size} files"
        is SharePayload.Link -> middleEllipsize(payload.url)
        SharePayload.Empty -> "Nothing to share"
    }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(cs.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            val bmp = thumb
            if (bmp != null) {
                androidx.compose.foundation.Image(
                    bitmap = bmp,
                    contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(
                    imageVector = if (payload is SharePayload.Link) Icons.Rounded.Link else Icons.Rounded.InsertDriveFile,
                    contentDescription = null,
                    tint = cs.onPrimaryContainer,
                    modifier = Modifier.size(26.dp),
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                color = cs.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("AirDrop", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = cs.primary)
                if (sizeText.isNotBlank()) {
                    Text("\u00b7", fontSize = 13.sp, color = cs.onSurfaceVariant)
                    Text(sizeText, fontSize = 13.sp, color = cs.onSurfaceVariant)
                }
            }
        }
        Surface(
            onClick = onDismiss,
            shape = CircleShape,
            color = cs.surfaceContainerHighest,
            modifier = Modifier.size(40.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Close, contentDescription = "Close", tint = cs.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun DeviceCard(peer: AirDropPeer, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(24.dp),
        color = if (selected) cs.primaryContainer else cs.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Icon(
                imageVector = peer.kind.toIcon(),
                contentDescription = null,
                tint = if (selected) cs.onPrimaryContainer else cs.onSurfaceVariant,
                modifier = Modifier.size(28.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = peer.displayTitle,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (selected) cs.onPrimaryContainer else cs.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                peer.mac?.let {
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = it,
                        fontSize = 11.5.sp,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        color = cs.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun HiddenDeviceCard(peer: AirDropPeer) {
    val cs = MaterialTheme.colorScheme
    val outline = cs.outlineVariant
    val shown = peer.name.ifBlank { null }?.takeIf { it != peer.mac } ?: "Unknown device"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .drawBehind {
                drawRoundRect(
                    color = outline,
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(24.dp.toPx()),
                    style = Stroke(
                        width = 1.dp.toPx(),
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                    ),
                )
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(peer.kind.toIcon(), contentDescription = null, tint = cs.outline, modifier = Modifier.size(28.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(shown, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            peer.mac?.let {
                Spacer(Modifier.height(3.dp))
                Text(it, fontSize = 11.5.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = cs.outline)
            }
        }
        Text("can\u2019t receive", fontSize = 11.sp, color = cs.outline)
    }
}

@Composable
private fun EmptyDevices(scanning: Boolean) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 18.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            modifier = Modifier.size(88.dp).clip(RoundedCornerShape(32.dp)).background(cs.primaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            if (scanning) {
                CircularProgressIndicator(modifier = Modifier.size(30.dp), strokeWidth = 4.dp, color = cs.onPrimaryContainer)
            } else {
                Icon(Icons.Rounded.Radar, contentDescription = null, tint = cs.onPrimaryContainer, modifier = Modifier.size(34.dp))
            }
        }
        Text(if (scanning) "Looking for devices\u2026" else "No devices yet", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = cs.onSurface)
        Text(
            "On the other device, open AirDrop and choose Everyone. Keep its screen on.",
            fontSize = 13.5.sp,
            color = cs.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 290.dp),
        )
    }
}

private fun DeviceKind.toIcon(): ImageVector = when (this) {
    DeviceKind.PHONE -> Icons.Rounded.Smartphone
    DeviceKind.LAPTOP -> Icons.Rounded.LaptopMac
    DeviceKind.TABLET -> Icons.Rounded.TabletMac
    DeviceKind.OTHER -> Icons.Rounded.Devices
}
