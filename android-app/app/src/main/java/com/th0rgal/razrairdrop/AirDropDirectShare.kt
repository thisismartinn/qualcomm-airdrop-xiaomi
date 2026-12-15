package com.th0rgal.razrairdrop

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.Person
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import org.json.JSONObject
import java.io.File

/**
 * Publishes live / recently discovered Apple AirDrop peers as Android Direct
 * Share targets so they appear directly in the top row of the native Android /
 * HyperOS Share Sheet for 1-tap sending.
 */
object AirDropDirectShare {
    private const val TAG = "AirDropDirectShare"
    const val SHARE_CATEGORY = "com.th0rgal.razrairdrop.category.AIRDROP_SHARE_TARGET"
    const val SHORTCUT_PREFIX = "airdrop_peer_"
    const val EXTRA_DIRECT_PEER_MAC = "com.th0rgal.razrairdrop.EXTRA_DIRECT_PEER_MAC"
    const val EXTRA_DIRECT_PEER_NAME = "com.th0rgal.razrairdrop.EXTRA_DIRECT_PEER_NAME"

    private const val PEERS_JSONL_PATH = "/data/local/tmp/awdl/peers.jsonl"
    private const val PEER_NAMES_TSV_PATH = "/data/local/tmp/awdl/peer_names.tsv"

    fun shortcutIdForMac(mac: String): String =
        SHORTCUT_PREFIX + mac.lowercase().replace(":", "")

    fun macFromShortcutId(shortcutId: String?): String? {
        if (shortcutId == null || !shortcutId.startsWith(SHORTCUT_PREFIX)) return null
        val hex = shortcutId.removePrefix(SHORTCUT_PREFIX)
        if (hex.length != 12 || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return hex.chunked(2).joinToString(":")
    }

    /**
     * Resolve a Direct Share shortcut MAC to an [AirDropPeer], enriching the
     * display name from peers.jsonl or peer_names.tsv if the launch intent did
     * not carry our custom EXTRA_DIRECT_PEER_NAME.
     */
    fun resolvePeer(mac: String, hintName: String = ""): AirDropPeer {
        val norm = mac.trim().lowercase()
        var name = hintName.trim()
        if (name.isBlank()) {
            runCatching {
                val f = File(PEERS_JSONL_PATH)
                if (f.canRead()) {
                    f.readLines().forEach { line ->
                        if (line.isBlank()) return@forEach
                        val obj = JSONObject(line)
                        if (obj.optString("mac").trim().lowercase() == norm) {
                            val n = obj.optString("name").trim()
                            if (n.isNotBlank()) name = n
                        }
                    }
                }
            }
        }
        if (name.isBlank()) {
            runCatching {
                val f = File(PEER_NAMES_TSV_PATH)
                if (f.canRead()) {
                    f.readLines().forEach { line ->
                        val parts = line.split('\t')
                        if (parts.size >= 2 && parts[0].trim().lowercase() == norm) {
                            val n = parts[1].trim()
                            if (n.isNotBlank()) name = n
                        }
                    }
                }
            }
        }
        return AirDropPeer(
            id = norm,
            name = name,
            mac = norm,
            rssi = null,
            discoveredViaAirDrop = true,
            kind = inferDeviceKind(name),
        )
    }

    /**
     * Refresh dynamic Direct Share shortcuts from live peers + known peer cache.
     * Safe to call from any thread; fails silently if launcher/OS rejects shortcuts.
     */
    fun publishPeers(context: Context, livePeers: List<AirDropPeer> = emptyList()) {
        val appCtx = context.applicationContext
        val merged = linkedMapOf<String, AirDropPeer>()
        for (p in livePeers) {
            val m = p.mac?.lowercase() ?: continue
            if (p.displayTitle.isNotBlank()) merged[m] = p
        }
        // Merge peers.jsonl (written by owly standalone with RSSI & device name)
        runCatching {
            val f = File(PEERS_JSONL_PATH)
            if (f.canRead()) {
                f.readLines().forEach { line ->
                    if (line.isBlank()) return@forEach
                    val obj = JSONObject(line)
                    val mac = obj.optString("mac").trim().lowercase()
                    val name = obj.optString("name").trim()
                    if (mac.length == 17 && !merged.containsKey(mac)) {
                        merged[mac] = AirDropPeer(
                            id = mac,
                            name = name,
                            mac = mac,
                            rssi = if (obj.isNull("rssi")) null else obj.optInt("rssi"),
                            discoveredViaAirDrop = true,
                            kind = inferDeviceKind(name),
                        )
                    }
                }
            }
        }
        // Merge persisted peer_names.tsv so recently used Mac/iPhone stays pinned in Direct Share
        runCatching {
            val f = File(PEER_NAMES_TSV_PATH)
            if (f.canRead()) {
                f.readLines().forEach { line ->
                    val parts = line.split('\t')
                    if (parts.size >= 2) {
                        val mac = parts[0].trim().lowercase()
                        val name = parts[1].trim()
                        if (mac.length == 17 && name.isNotBlank() && !merged.containsKey(mac)) {
                            merged[mac] = AirDropPeer(
                                id = mac,
                                name = name,
                                mac = mac,
                                rssi = null,
                                discoveredViaAirDrop = false,
                                kind = inferDeviceKind(name),
                            )
                        }
                    }
                }
            }
        }

        val maxCount = runCatching {
            ShortcutManagerCompat.getMaxShortcutCountPerActivity(appCtx).coerceIn(1, 4)
        }.getOrDefault(4)

        val targets = merged.values
            .filter { it.mac != null && it.name.isNotBlank() }
            .sortedByDescending { (if (it.discoveredViaAirDrop) 1000 else 0) + (it.rssi ?: -100) }
            .take(maxCount)

        if (targets.isEmpty()) return

        runCatching {
            val icon = IconCompat.createWithResource(appCtx, R.mipmap.ic_launcher)
            val shortcuts = targets.mapIndexed { idx, peer ->
                val mac = peer.mac!!
                val label = peer.displayTitle
                val person = Person.Builder()
                    .setName(label)
                    .setKey(mac)
                    .setIcon(icon)
                    .build()
                val intent = Intent(appCtx, ShareActivity::class.java).apply {
                    action = Intent.ACTION_SEND
                    putExtra(EXTRA_DIRECT_PEER_MAC, mac)
                    putExtra(EXTRA_DIRECT_PEER_NAME, label)
                }
                ShortcutInfoCompat.Builder(appCtx, shortcutIdForMac(mac))
                    .setShortLabel(label)
                    .setLongLabel("$label (AirDrop)")
                    .setIcon(icon)
                    .setPerson(person)
                    .setLongLived(true)
                    .setRank(idx)
                    .setCategories(setOf(SHARE_CATEGORY))
                    .setIntent(intent)
                    .build()
            }
            ShortcutManagerCompat.setDynamicShortcuts(appCtx, shortcuts)
            Log.i(TAG, "Published ${shortcuts.size} Direct Share AirDrop target(s)")
        }.onFailure { e ->
            Log.w(TAG, "Failed publishing Direct Share shortcuts", e)
        }
    }
}
