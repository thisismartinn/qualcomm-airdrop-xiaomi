package com.th0rgal.razrairdrop

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Inferred device category used to pick the right icon in the UI. */
enum class DeviceKind { PHONE, LAPTOP, TABLET, OTHER }

/** Infer [DeviceKind] from a human-readable device name or model string. */
fun inferDeviceKind(name: String): DeviceKind {
    val lower = name.lowercase()
    return when {
        lower.contains("iphone") || lower.contains("razr") || lower.contains("pixel") ||
            lower.contains("galaxy") || lower.contains("phone") -> DeviceKind.PHONE
        lower.contains("macbook") || lower.contains("imac") || lower.contains("mac") ||
            lower.contains("m2air") || lower.contains("laptop") -> DeviceKind.LAPTOP
        lower.contains("ipad") || lower.contains("tablet") -> DeviceKind.TABLET
        else -> DeviceKind.OTHER
    }
}

enum class ReceiveMode(val wire: String, val label: String) {
    OFF("off", "Off"),
    ASK("ask", "Ask"),
    AUTO("auto", "Auto-accept");

    companion object {
        fun fromWire(value: String?): ReceiveMode = when (value?.lowercase()) {
            "ask" -> ASK
            "auto" -> AUTO
            else -> OFF
        }
    }
}

data class AirDropPeer(
    val id: String,
    val name: String,
    val mac: String?,
    val rssi: Int?,
    val discoveredViaAirDrop: Boolean = false,
    val kind: DeviceKind = DeviceKind.OTHER,
) {
    /** Human name first; falls back to MAC then raw id — never leads with an address when a name is known. */
    val displayTitle: String
        get() = name.ifBlank { mac ?: id }

    /** Subtitle line: RSSI + MAC/status in a subtle secondary position. */
    val displaySubtitle: String
        get() = buildString {
            rssi?.let { append("${it} dBm") }
            mac?.let {
                if (isNotEmpty()) append("  ·  ")
                append(it)
            }
            if (isEmpty() && !discoveredViaAirDrop) append("AWDL only")
        }
}

data class AirDropState(
    val moduleInstalled: Boolean = true,
    val rootAvailable: Boolean = true,
    val driverLoaded: Boolean = false,
    val awdlEnabled: Boolean = false,
    val awdlStatus: String = "",
    val standaloneRunning: Boolean = false,
    val receiveRunning: Boolean = false,
    val daemonRunning: Boolean = false,
    val discoverable: Boolean = false,
    val mode: ReceiveMode = ReceiveMode.OFF,
    val preferredMode: ReceiveMode = ReceiveMode.ASK,
    val deviceName: String = android.os.Build.MODEL,
    val downloadDir: String = "/sdcard/Download/AirDrop",
    val mediaDir: String = "/sdcard/DCIM/AirDrop",
    val channel: Int = 149,
    val freq: Int = 5745,
    val mac: String = "02:17:f2:60:00:02",
    val autoStart: Boolean = false,
    val everyoneUntil: Long = 0L,
    val wifiOffAuto: Boolean = true,
    val wifiSuspended: Boolean = false,
    val xiaomiShareSync: Boolean = false,
    val xosEnabled: Boolean = false,
    val xosServiceReady: Boolean = false,
    val wonderSysctl: Boolean = false,
    val xosActive: Boolean = false,
    val pendingRequest: String = "",
    val lastError: String = "",
    val peers: List<AirDropPeer> = emptyList(),
)

/** One-line status used in notifications and the main screen. */
fun AirDropState.statusLine(): String {
    if (!discoverable) return "AirDrop is off"
    val parts = mutableListOf("AirDrop is on")
    if (wifiSuspended) parts += "Wi-Fi off"
    if (everyoneUntil > 0L) parts += "Everyone" else parts += "Off after 10 min idle"
    return parts.joinToString(" \u00b7 ")
}

data class SendResult(
    val ok: Boolean,
    val message: String,
)

object AirDropController {
    private const val APP_SHARED_DIR = "/data/user/0/com.th0rgal.razrairdrop/no_backup/awdl"
    private const val STATE_JSON_PATH = "$APP_SHARED_DIR/state.json"
    private const val IPC_DIR_PATH = "$APP_SHARED_DIR/ipc"
    private val CTL_CANDIDATES = listOf(
        "/data/adb/modules/razr-airdrop/bin/airdropctl",
    )

    private fun shellQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    private fun resolveCtlCommand(subcommand: String): String {
        val checks = CTL_CANDIDATES.joinToString(" || ") { path ->
            "[ -x $path ] && exec $path $subcommand"
        }
        return "$checks || { echo '{\"module_missing\":true}'; exit 127; }"
    }

    private data class ExecOutput(val exitCode: Int, val stdout: String, val stderr: String)

    /**
     * Rootless IPC via airdropd (<app_private>/no_backup/awdl/ipc/<id>.req -> .resp/.rc).
     * Returns null if the IPC directory is unavailable/unwritable or airdropd doesn't reply.
     */
    /** Set when airdropd accepted the request but did not answer in time (it may still be running it). */
    private val ipcTimedOut = java.util.concurrent.atomic.AtomicBoolean(false)

    private suspend fun runViaIpcPayload(payload: String, timeoutMs: Long = 20_000L): ExecOutput? =
        withContext(Dispatchers.IO) {
            val ipcDir = File(IPC_DIR_PATH)
            if (!ipcDir.isDirectory) runCatching { ipcDir.mkdirs() }
            if (!ipcDir.isDirectory || !ipcDir.canWrite()) return@withContext null
            val id = "${System.currentTimeMillis()}-${(Math.random() * 1_000_000).toInt()}"
            val tmpFile = File(ipcDir, "$id.tmp")
            val reqFile = File(ipcDir, "$id.req")
            val respFile = File(ipcDir, "$id.resp")
            val rcFile = File(ipcDir, "$id.rc")
            try {
                tmpFile.writeText(payload)
                if (!tmpFile.renameTo(reqFile)) {
                    tmpFile.delete()
                    return@withContext null
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                while (System.currentTimeMillis() < deadline) {
                    if (respFile.exists()) {
                        val out = respFile.readText().trim()
                        val rc = runCatching { rcFile.readText().trim().toInt() }.getOrDefault(0)
                        respFile.delete()
                        rcFile.delete()
                        return@withContext ExecOutput(rc, out, "")
                    }
                    Thread.sleep(100)
                }
                // If airdropd already picked the request up (the .req file is gone) it is still
                // executing it: do NOT run it a second time through su.
                val consumed = !reqFile.exists()
                reqFile.delete()
                ipcTimedOut.set(consumed)
                null
            } catch (_: Exception) {
                tmpFile.delete()
                reqFile.delete()
                null
            }
        }

    private fun isMutating(verb: String): Boolean {
        val v = verb.substringBefore(' ')
        return v in setOf(
            "toggle", "start", "stop", "set-mode", "set-config", "set-xos", "arm-xiaomi-share",
            "restart", "everyone", "send", "accept", "decline", "load", "cancel",
            "ensure-radio", "release-radio",
        )
    }

    private suspend fun runCtl(subcommand: String, timeoutMs: Long = 20_000L): ExecOutput {
        ipcTimedOut.set(false)
        runViaIpcPayload(subcommand, timeoutMs)?.let { return it }
        if (ipcTimedOut.get() && isMutating(subcommand)) {
            return ExecOutput(
                -2, "",
                "AirDrop is taking longer than expected ($subcommand). It may still be working \u2014 check state or Restart AirDrop.",
            )
        }
        return runRoot(resolveCtlCommand(subcommand), timeoutMs = maxOf(timeoutMs, 30_000L) + 15_000L)
    }

    /** Shell-free structured argv IPC (@argv + one verbatim arg per line) with quoted su fallback. */
    private suspend fun runCtlArgs(args: List<String>, timeoutMs: Long = 20_000L): ExecOutput {
        if (args.isEmpty()) return ExecOutput(2, "", "Empty command")
        val cleanArgs = args.map { it.replace('\n', ' ').replace('\r', ' ') }
        val payload = buildString {
            append("@argv\n")
            cleanArgs.forEach { append(it).append('\n') }
        }
        ipcTimedOut.set(false)
        runViaIpcPayload(payload, timeoutMs)?.let { return it }
        val verb = cleanArgs.first()
        if (ipcTimedOut.get() && isMutating(verb)) {
            return ExecOutput(
                -2, "",
                "AirDrop is taking longer than expected ($verb). It may still be working \u2014 check state or Restart AirDrop.",
            )
        }
        val quotedCmd = cleanArgs.joinToString(" ") { shellQuote(it) }
        return runRoot(resolveCtlCommand(quotedCmd), timeoutMs = maxOf(timeoutMs, 30_000L) + 15_000L)
    }

    private suspend fun runRoot(command: String, timeoutMs: Long = 60_000L): ExecOutput = withContext(Dispatchers.IO) {
        try {
            val proc = ProcessBuilder("su", "-c", command).start()
            val out = StringBuilder()
            val err = StringBuilder()
            val t1 = Thread { runCatching { out.append(proc.inputStream.bufferedReader().readText()) } }.apply { start() }
            val t2 = Thread { runCatching { err.append(proc.errorStream.bufferedReader().readText()) } }.apply { start() }
            if (!proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly()
                return@withContext ExecOutput(-2, "", "Command timed out after ${timeoutMs / 1000}s")
            }
            t1.join(2000); t2.join(2000)
            ExecOutput(proc.exitValue(), out.toString().trim(), err.toString().trim())
        } catch (e: Exception) {
            ExecOutput(-1, "", e.message ?: "Failed to invoke su")
        }
    }

    /** Fast non-root read of cached state.json written by airdropd/airdropctl. */
    fun readCachedState(): AirDropState? {
        val file = File(STATE_JSON_PATH)
        if (!file.canRead()) return null
        return runCatching { parseStateJson(file.readText()) }.getOrNull()
    }

    suspend fun getStatus(): AirDropState {
        val res = runCtl("status")
        return parseCommandState(res)
    }

    suspend fun loadDriver(force: Boolean = false): AirDropState {
        val arg = if (force) "load --force" else "load"
        val res = runCtl(arg, timeoutMs = 30_000L)
        return parseCommandState(res)
    }

    /** Bounce the AirDrop stack (receiver + owly + awdl0). [full] also reloads the driver. */
    suspend fun restart(full: Boolean = false, context: Context? = null): AirDropState {
        val res = runCtl(if (full) "restart --full" else "restart", timeoutMs = 60_000L)
        return parseCommandState(res)
    }

    /** "Everyone for N minutes": receive from any device, then switch off automatically. */
    suspend fun everyone(minutes: Int = 10, context: Context? = null): AirDropState {
        val res = runCtl("everyone $minutes", timeoutMs = 60_000L)
        return parseCommandState(res)
    }

    suspend fun everyoneSeconds(seconds: Int, context: Context? = null): AirDropState {
        val res = runCtl("everyone ${seconds}s", timeoutMs = 60_000L)
        return parseCommandState(res)
    }

    /** Arm HyperOS native Xiaomi Share ("Everyone for 10 min") via Settings.System mishare_switch_status=2. */
    suspend fun armNativeXiaomiShare(context: Context? = null): AirDropState {
        val res = runCtl("arm-xiaomi-share", timeoutMs = 15_000L)
        return parseCommandState(res)
    }

    /** Enable or disable Native HyperOS Xiaomi Share Dual Mode (xos_bridge HAL + Share Sheet entry). */
    suspend fun setNativeXiaomiShare(enabled: Boolean, context: Context? = null): AirDropState {
        val res = runCtl("set-xos ${if (enabled) 1 else 0}", timeoutMs = 20_000L)
        return parseCommandState(res)
    }

    suspend fun toggle(context: Context? = null): AirDropState {
        val res = runCtl("toggle", timeoutMs = 60_000L)
        return parseCommandState(res)
    }

    suspend fun setMode(mode: ReceiveMode, context: Context? = null): AirDropState {
        val res = runCtl("set-mode ${mode.wire}", timeoutMs = 60_000L)
        return parseCommandState(res)
    }

    suspend fun setConfig(
        deviceName: String,
        downloadDir: String,
        channel: Int,
        autoStart: Boolean,
        wifiOffAuto: Boolean = true,
        xiaomiShareSync: Boolean = false,
        context: Context? = null,
    ): AirDropState {
        val res = runCtlArgs(
            listOf(
                "set-config",
                "--name", deviceName.trim().ifBlank { android.os.Build.MODEL },
                "--dir", downloadDir.trim().ifBlank { "/sdcard/Download/AirDrop" },
                "--channel", channel.toString(),
                "--auto-start", if (autoStart) "1" else "0",
                "--wifi-off", if (wifiOffAuto) "auto" else "never",
                "--xiaomi-share-sync", if (xiaomiShareSync) "1" else "0",
            ),
            timeoutMs = 60_000L,
        )
        return parseCommandState(res)
    }

    suspend fun ensureRadio(): AirDropState {
        val res = runCtl("ensure-radio", timeoutMs = 60_000L)
        return parseCommandState(res)
    }

    suspend fun releaseRadio(): AirDropState {
        val res = runCtl("release-radio")
        return parseCommandState(res)
    }

    suspend fun browse(seconds: Int = 5): Pair<List<AirDropPeer>, String?> {
        val res = runCtl("browse $seconds", timeoutMs = (seconds + 15) * 1000L)
        if (res.exitCode == 127) {
            return emptyList<AirDropPeer>() to "The AirDrop Magisk module is not installed."
        }
        if (res.exitCode == -1) {
            return emptyList<AirDropPeer>() to "Root (su) is unavailable."
        }
        val jsonLine = extractJsonLine(res.stdout) ?: return emptyList<AirDropPeer>() to (
            res.stderr.ifBlank { res.stdout.ifBlank { "No response from airdropctl browse" } }
        )
        return runCatching {
            val obj = JSONObject(jsonLine)
            val merged = linkedMapOf<String, AirDropPeer>()

            // 1. Parse owly browse output lines (AirDrop /Discover responders)
            val rawLines = obj.optJSONArray("raw_lines") ?: JSONArray()
            val macRegex = Regex("([0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5})")
            val ipv6LinkLocalRegex = Regex("\\[?(fe80::[0-9a-fA-F:]+)(?:%[^\\]\\s:]+)?\\]?(?::\\d+)?", RegexOption.IGNORE_CASE)
            // Noise prefixes that owly sometimes emits before or after the peer name
            val noiseLinePrefix = Regex("^(trying AWDL peer|using fixed-channel|waiting for|no AirDrop)", RegexOption.IGNORE_CASE)
            val errorLine = Regex(
                "^(owly|error|warn(ing)?|failed|panic|thread|usage)\\b|ENODEV|No such device|not found|permission denied",
                RegexOption.IGNORE_CASE,
            )
            for (i in 0 until rawLines.length()) {
                val line = rawLines.optString(i).trim()
                if (line.isBlank()) continue
                if (noiseLinePrefix.containsMatchIn(line)) continue
                // Tool/error output is not a device (e.g. "owly: awdl0: ENODEV: No such device")
                if (errorLine.containsMatchIn(line)) continue

                val explicitMac = macRegex.find(line)?.groupValues?.get(1)?.lowercase()
                val ipv6Match = ipv6LinkLocalRegex.find(line)?.groupValues?.get(1)
                val mac = explicitMac ?: ipv6Match?.let { eui64MacFromLinkLocal(it) }

                // owly browse lines: "<Name>\t[fe80::...]:port  flags=0x…"  OR
                //                   "<Name>  <fe80::…>  flags=0x…"
                // Strip addresses / flags; take the leading human-readable name.
                val cleanedName = line
                    .replace(ipv6LinkLocalRegex, "")
                    .replace(Regex("flags=0x[0-9a-fA-F]+", RegexOption.IGNORE_CASE), "")
                    .replace(macRegex, "")
                    // Split on first tab to isolate name in tab-separated formats
                    .substringBefore('\t')
                    .replace(Regex("\\s+"), " ")
                    .trim(' ', '\t', '-', '(', ')', ':', '[', ']')

                // A real AirDrop responder line carries an address; anything else is not sendable.
                if (explicitMac == null && ipv6Match == null) continue
                // owly prints `<12-hex receiver id> "<display name>"`. The id is an internal
                // identifier, not something to show; keep only the quoted display name.
                val displayName = Regex("^[0-9a-fA-F]{12}\\s+\"(.*)\"$").find(cleanedName)?.groupValues?.get(1)
                    ?: cleanedName.replace(Regex("^[0-9a-fA-F]{12}\\s+"), "").trim('"', ' ')
                val name = displayName.ifBlank { mac ?: line }
                val key = mac ?: name
                merged[key] = AirDropPeer(
                    id = key,
                    name = name,
                    mac = mac,
                    rssi = null,
                    discoveredViaAirDrop = true,
                    kind = inferDeviceKind(name),
                )
            }

            // 2. Merge AWDL peers from peers.txt (enriches MAC / RSSI and ensures raw AWDL peers appear)
            val peersArr = obj.optJSONArray("peers") ?: JSONArray()
            for (i in 0 until peersArr.length()) {
                val p = peersArr.optJSONObject(i) ?: continue
                val mac = p.optString("mac").trim().lowercase()
                if (mac.isBlank()) continue
                val name = p.optString("name").trim()
                val rssi = if (p.isNull("rssi")) null else p.optInt("rssi")
                val existing = merged[mac]
                if (existing != null) {
                    // Prefer the AirDrop-discovered human name; enrich with RSSI from peers.txt
                    val bestName = existing.name.ifBlank { name }
                    merged[mac] = existing.copy(
                        name = bestName,
                        rssi = rssi ?: existing.rssi,
                        kind = inferDeviceKind(bestName),
                    )
                } else {
                    merged[mac] = AirDropPeer(
                        id = mac,
                        name = name,
                        mac = mac,
                        rssi = rssi,
                        discoveredViaAirDrop = false,
                        kind = inferDeviceKind(name),
                    )
                }
            }
            merged.values.toList() to null
        }.getOrElse { e ->
            emptyList<AirDropPeer>() to (e.message ?: "Failed to parse browse output")
        }
    }

    /** Copy a root-owned file (e.g. a received photo) into [dst] so the app can decode it. */
    suspend fun copyForPreview(src: String, dst: File): Boolean {
        // Pre-create as app UID (0600) so root only writes content without needing chmod 666.
        runCatching { dst.writeBytes(ByteArray(0)) }
        val q = shellQuote(src)
        val d = shellQuote(dst.absolutePath)
        val res = runCatching { runRoot("cat $q > $d && chmod 600 $d", timeoutMs = 20_000L) }.getOrNull()
        return res != null && res.exitCode == 0 && dst.length() > 0
    }

    /**
     * Opens (or shares) a received file through root: looks the file up in MediaStore so viewers get
     * a proper content:// URI, falling back to file:// when it has not been indexed yet.
     */
    suspend fun openSaved(path: String, share: Boolean): Boolean {
        if (path.isBlank()) return false
        val where = shellQuote("_data='" + path.replace("'", "''") + "'")
        val action = if (share) "android.intent.action.SEND" else "android.intent.action.VIEW"
        val launch = if (share) {
            "am start --user 0 -a $action -t \"\$mime\" --eu android.intent.extra.STREAM \"\$uri\" --grant-read-uri-permission"
        } else {
            "am start --user 0 -a $action -d \"\$uri\" -t \"\$mime\" --grant-read-uri-permission"
        }
        val script = """
            q() { content query --uri content://media/external/file --projection _id:mime_type --where $where 2>/dev/null | head -n 1; }
            r="${'$'}(q)"
            if [ -z "${'$'}r" ]; then
              am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d ${shellQuote("file://$path")} >/dev/null 2>&1
              sleep 2; r="${'$'}(q)"
            fi
            id="${'$'}(printf '%s' "${'$'}r" | sed -n 's/.*_id=\([0-9]*\).*/\1/p')"
            mime="${'$'}(printf '%s' "${'$'}r" | sed -n 's/.*mime_type=\([^,]*\).*/\1/p')"
            [ -n "${'$'}mime" ] || mime="*/*"
            if [ -n "${'$'}id" ]; then uri="content://media/external/file/${'$'}id"; else uri=${shellQuote("file://$path")}; fi
            $launch
        """.trimIndent()
        val res = runCatching { runRoot(script, timeoutMs = 20_000L) }.getOrNull()
        return res != null && res.exitCode == 0
    }

    suspend fun sendFiles(
        peer: AirDropPeer,
        filePaths: List<String>,
        thumbPath: String? = null,
        iconDir: File? = null,
    ): SendResult {
        if (filePaths.isEmpty()) return SendResult(false, "No files to send")
        val args = mutableListOf("send")
        when {
            !peer.mac.isNullOrBlank() -> { args += "--mac"; args += peer.mac }
            peer.name.isNotBlank() -> { args += "--to"; args += peer.name }
        }
        val totalBytes = filePaths.sumOf { p -> runCatching { File(p).length() }.getOrDefault(0L) }
        val timeoutMs = ((totalBytes / 30_000L) * 1000L + 60_000L).coerceIn(180_000L, 1_800_000L)
        // Small JPEG the receiver (iPhone/Mac) can show in its prompt; write into app-owned cacheDir
        // (readable by root airdropctl/owly) with private 0600 permissions.
        val iconSources = listOfNotNull(thumbPath, filePaths.firstOrNull())
        val targetDir = iconDir ?: File(filePaths.first()).parentFile ?: File(IPC_DIR_PATH)
        val iconFile = File(targetDir, "send_icon_${System.currentTimeMillis()}.jpg")
        val hasIcon = iconSources.any { AirDropThumb.writeSendIcon(it, iconFile.absolutePath) }
        if (hasIcon) {
            args += "--icon"
            args += iconFile.absolutePath
        }
        args += "--"
        args.addAll(filePaths)
        return try {
            val res = runCtlArgs(args, timeoutMs = timeoutMs)
            parseSendResult(res)
        } finally {
            if (hasIcon) runCatching { iconFile.delete() }
        }
    }

    /** State of the send in flight: bytes (0 until data flows) and which step it is on. */
    data class SendProgress(val sent: Long, val total: Long, val stage: String)

    /** Stage is idle | preparing | finding | waiting | sending; null when it can't be read. */
    suspend fun sendProgress(): SendProgress? {
        val res = runCatching { runCtl("send-progress", timeoutMs = 4_000L) }.getOrNull() ?: return null
        val parts = res.stdout.trim().lines().lastOrNull()?.trim()?.split(Regex("\\s+")) ?: return null
        val sent = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val total = parts.getOrNull(1)?.toLongOrNull() ?: return null
        return SendProgress(sent, total, parts.getOrNull(2) ?: if (total > 0) "sending" else "finding")
    }

    /** Abort an in-flight send (kills owly in the module). */
    suspend fun cancelSend() {
        runCatching { runCtl("cancel", timeoutMs = 10_000L) }
    }

    suspend fun sendUrl(peer: AirDropPeer, url: String): SendResult {
        val args = mutableListOf("send")
        when {
            !peer.mac.isNullOrBlank() -> { args += "--mac"; args += peer.mac }
            peer.name.isNotBlank() -> { args += "--to"; args += peer.name }
        }
        args += "--url"
        args += url
        val res = runCtlArgs(args, timeoutMs = 45_000L)
        return parseSendResult(res)
    }

    suspend fun acceptIncoming(context: Context? = null): Boolean {
        val res = runCtl("accept")
        return res.exitCode == 0
    }

    suspend fun declineIncoming(context: Context? = null): Boolean {
        val res = runCtl("decline")
        return res.exitCode == 0
    }

    suspend fun readLogs(minutes: Int = 30): String {
        val res = runCtl("logs --since $minutes")
        return res.stdout.ifBlank { res.stderr.ifBlank { "No logs yet." } }
    }

    private fun parseSendResult(res: ExecOutput): SendResult {
        val jsonLine = extractJsonLine(res.stdout)
        if (jsonLine != null) {
            runCatching {
                val obj = JSONObject(jsonLine)
                val ok = obj.optBoolean("ok", res.exitCode == 0)
                val msg = obj.optString("output")
                    .ifBlank { obj.optString("error") }
                    .ifBlank { if (ok) "Sent via AirDrop" else "Transfer failed (exit ${res.exitCode})" }
                return SendResult(ok, msg)
            }
        }
        val fallback = (res.stdout + "\n" + res.stderr).trim()
            .ifBlank { if (res.exitCode == 0) "Sent via AirDrop" else "Transfer failed (exit ${res.exitCode})" }
        return SendResult(res.exitCode == 0, fallback)
    }

    private fun parseCommandState(res: ExecOutput): AirDropState {
        if (res.exitCode == -1) {
            return (readCachedState() ?: AirDropState()).copy(
                rootAvailable = false,
                lastError = "Root access (su) required. Grant root in Magisk / KernelSU.",
            )
        }
        if (res.exitCode == 127 || res.stdout.contains("\"module_missing\":true")) {
            return AirDropState(
                moduleInstalled = false,
                rootAvailable = true,
                lastError = "Flash the AirDrop module zip in Magisk / KernelSU and reboot.",
            )
        }
        val jsonLine = extractJsonLine(res.stdout)
        if (jsonLine != null) {
            return runCatching { parseStateJson(jsonLine) }.getOrElse {
                AirDropState(lastError = "Malformed status JSON: ${it.message}")
            }
        }
        return (readCachedState() ?: AirDropState()).copy(
            lastError = res.stderr.ifBlank { res.stdout.ifBlank { "Command failed (exit ${res.exitCode})" } },
        )
    }

    private fun extractJsonLine(text: String): String? =
        text.lineSequence().map { it.trim() }.lastOrNull { it.startsWith("{") && it.endsWith("}") }

    /**
     * Derive the 6-byte MAC address from an EUI-64 IPv6 link-local address
     * (e.g. fe80::1c57:dcff:fee0:54d7 -> 1e:57:dc:e0:54:d7).
     */
    private fun eui64MacFromLinkLocal(addr: String): String? = runCatching {
        val bytes = java.net.InetAddress.getByName(addr).address
        if (bytes.size != 16) return null
        if ((bytes[11].toInt() and 0xff) != 0xff || (bytes[12].toInt() and 0xff) != 0xfe) return null
        val b0 = (bytes[8].toInt() and 0xff) xor 0x02
        val b1 = bytes[9].toInt() and 0xff
        val b2 = bytes[10].toInt() and 0xff
        val b3 = bytes[13].toInt() and 0xff
        val b4 = bytes[14].toInt() and 0xff
        val b5 = bytes[15].toInt() and 0xff
        "%02x:%02x:%02x:%02x:%02x:%02x".format(b0, b1, b2, b3, b4, b5)
    }.getOrNull()

    private fun parseStateJson(raw: String): AirDropState {
        val obj = JSONObject(raw)
        val peersArr = obj.optJSONArray("peers") ?: JSONArray()
        val peers = buildList {
            for (i in 0 until peersArr.length()) {
                val p = peersArr.optJSONObject(i) ?: continue
                val mac = p.optString("mac").trim()
                if (mac.isNotBlank()) {
                    val name = p.optString("name").trim()
                    add(
                        AirDropPeer(
                            id = mac,
                            name = name,
                            mac = mac,
                            rssi = if (p.isNull("rssi")) null else p.optInt("rssi"),
                            kind = inferDeviceKind(name),
                        )
                    )
                }
            }
        }
        return AirDropState(
            moduleInstalled = true,
            rootAvailable = true,
            driverLoaded = obj.optBoolean("driver_loaded", false),
            awdlEnabled = obj.optBoolean("awdl_enabled", false),
            awdlStatus = obj.optString("awdl_status", ""),
            standaloneRunning = obj.optBoolean("standalone_running", false),
            receiveRunning = obj.optBoolean("receive_running", false),
            daemonRunning = obj.optBoolean("daemon_running", false),
            discoverable = obj.optBoolean("discoverable", false),
            mode = ReceiveMode.fromWire(obj.optString("mode", "off")),
            preferredMode = ReceiveMode.fromWire(obj.optString("preferred_mode", "ask")),
            deviceName = obj.optString("device_name", android.os.Build.MODEL),
            downloadDir = obj.optString("download_dir", "/sdcard/Download/AirDrop"),
            mediaDir = obj.optString("media_dir", "/sdcard/DCIM/AirDrop"),
            channel = obj.optInt("channel", 149),
            freq = obj.optInt("freq", 5745),
            mac = obj.optString("mac", "02:17:f2:60:00:02"),
            autoStart = obj.optBoolean("auto_start", false),
            everyoneUntil = obj.optLong("everyone_until", 0L),
            wifiOffAuto = obj.optString("wifi_off_mode", "auto") != "never",
            wifiSuspended = obj.optBoolean("wifi_suspended", false),
            xiaomiShareSync = obj.optBoolean("xiaomi_share_sync", false),
            xosEnabled = obj.optBoolean("xos_enabled", false),
            xosServiceReady = obj.optBoolean("xos_service_ready", false),
            wonderSysctl = obj.optBoolean("wonder_sysctl", false),
            xosActive = obj.optBoolean("xos_active", false),
            pendingRequest = obj.optString("pending_request", ""),
            lastError = obj.optString("last_error", ""),
            peers = peers,
        )
    }
}
