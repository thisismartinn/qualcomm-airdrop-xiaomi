package com.th0rgal.razrairdrop

/**
 * Pure-Kotlin Apple Continuity BLE AirDrop (Type 0x05) TLV parser and
 * close-distance Share-Sheet burst classifier.
 *
 * Kept Android-framework-free so every TLV edge case and RSSI/cadence rule
 * is verified directly by JVM unit tests.
 *
 * Apple Continuity AirDrop TLV wire layout (inside Company ID 0x004C):
 *   byte 0:      0x05  (Continuity Type = AirDrop)
 *   byte 1:      0x12  (Length = 18 bytes)
 *   bytes 2..5:  0x00 * 4 in v1, or 4-byte token/header in v2/v3+ (e.g. 40b2be14)
 *   bytes 6..9:  0x00 * 4 (reserved zeros)
 *   byte 10:     version (0x01 for v1, 0x03 for modern AirDrop v3)
 *   bytes 11..18: 4 x 2-byte truncated SHA-256 contact hashes
 *   byte 19:     0x00 (trailing zero)
 */
object AppleContinuityAirDrop {
    const val APPLE_COMPANY_ID = 0x004C
    const val TYPE_AIRDROP = 0x05
    const val AIRDROP_PAYLOAD_LEN = 0x12 // 18 bytes

    const val DEFAULT_CLOSE_RSSI_DBM = -60
    const val PRESET_TOUCH_RSSI_DBM = -52
    const val PRESET_CLOSE_RSSI_DBM = -60
    const val PRESET_NEARBY_RSSI_DBM = -70
    const val ULTRA_CLOSE_RSSI_DBM = -48
    const val MIN_BURST_PACKETS = 2

    data class AirDropBeacon(
        val version: Int,
        val hasNonZeroContactHash: Boolean,
        val hashFingerprint: String,
        val tlvOffset: Int,
    )

    data class BurstSample(
        val address: String,
        val rssi: Int,
        val beacon: AirDropBeacon,
        val timestampMs: Long = 0L,
    )

    data class ConfirmationDecision(
        val shouldTrigger: Boolean,
        val autoEnableUltraClose: Boolean,
        val medianRssi: Int,
        val packetCount: Int,
        val senderKey: String,
        val hasContactHash: Boolean,
        val rejectReason: String? = null,
    )

    /**
     * Walk all Continuity TLVs inside an Apple 0x004C manufacturer-data payload
     * and return the first valid AirDrop (0x05) record, handling both standalone
     * frames (offset 0) and compound Continuity advertisements (e.g. 0x10 + 0x05).
     */
    fun parseAirDropBeacon(manufacturerData: ByteArray?): AirDropBeacon? {
        if (manufacturerData == null || manufacturerData.size < 2 + AIRDROP_PAYLOAD_LEN) {
            return null
        }
        var offset = 0
        while (offset + 2 <= manufacturerData.size) {
            val type = manufacturerData[offset].toInt() and 0xFF
            val len = manufacturerData[offset + 1].toInt() and 0xFF
            val valueStart = offset + 2
            val valueEnd = valueStart + len
            if (len == 0 || valueEnd > manufacturerData.size) {
                break
            }
            if (type == TYPE_AIRDROP && len == AIRDROP_PAYLOAD_LEN) {
                val version = manufacturerData[valueStart + 8].toInt() and 0xFF
                val trailingZeroOk = manufacturerData[valueStart + 17].toInt() == 0
                val midZerosOk = (4 until 8).all { manufacturerData[valueStart + it].toInt() == 0 }
                val leadZerosOk = (0 until 4).all { manufacturerData[valueStart + it].toInt() == 0 }
                val layoutOk = when {
                    version == 1 -> leadZerosOk && midZerosOk
                    version >= 2 -> midZerosOk && trailingZeroOk
                    else -> false
                }
                if (layoutOk) {
                    var nonZeroHash = false
                    var hashAcc = 0x811c9dc5.toInt()
                    for (i in 9 until 17) {
                        val b = manufacturerData[valueStart + i].toInt() and 0xFF
                        if (b != 0) nonZeroHash = true
                        hashAcc = (hashAcc xor b) * 0x01000193
                    }
                    val fp = if (nonZeroHash) {
                        Integer.toHexString(hashAcc).padStart(8, '0')
                    } else {
                        "zero"
                    }
                    return AirDropBeacon(
                        version = version,
                        hasNonZeroContactHash = nonZeroHash,
                        hashFingerprint = fp,
                        tlvOffset = offset,
                    )
                }
            }
            offset = valueEnd
        }
        return null
    }

    /** Compute integer median of a non-empty RSSI list (resistant to single multipath spikes). */
    fun medianRssi(values: List<Int>): Int {
        require(values.isNotEmpty())
        val sorted = values.sorted()
        val mid = sorted.size / 2
        return if (sorted.size % 2 == 1) {
            sorted[mid]
        } else {
            (sorted[mid - 1] + sorted[mid]) / 2
        }
    }

    /**
     * Evaluate packets collected during a Stage-2 LOW_LATENCY confirmation burst.
     * Picks the strongest qualifying sender that meets Share-Sheet signature,
     * sustained packet cadence, and close-distance median RSSI requirements.
     */
    fun evaluateBurst(
        samples: List<BurstSample>,
        thresholdDbm: Int = DEFAULT_CLOSE_RSSI_DBM,
        ultraCloseDbm: Int = ULTRA_CLOSE_RSSI_DBM,
        minPackets: Int = MIN_BURST_PACKETS,
        requireShareSheetHash: Boolean = true,
    ): ConfirmationDecision {
        // Drop Bluetooth Core Spec RSSI_NOT_AVAILABLE (127 / 0x7F) sentinel readings.
        val validSamples = samples.filter { it.rssi in -126..0 }
        if (validSamples.isEmpty()) {
            return ConfirmationDecision(
                shouldTrigger = false,
                autoEnableUltraClose = false,
                medianRssi = -127,
                packetCount = 0,
                senderKey = "",
                hasContactHash = false,
                rejectReason = "no_samples",
            )
        }

        val grouped = validSamples.groupBy { "${it.address}|${it.beacon.hashFingerprint}" }
        var bestPassing: ConfirmationDecision? = null
        var bestRejected: ConfirmationDecision? = null

        for ((key, group) in grouped) {
            val hasHash = group.any { it.beacon.hasNonZeroContactHash }
            val med = medianRssi(group.map { it.rssi })
            val count = group.size

            val reject = when {
                requireShareSheetHash && !hasHash -> "zero_contact_hash"
                count < minPackets -> "insufficient_cadence"
                med < thresholdDbm -> "too_far"
                else -> null
            }
            val decision = ConfirmationDecision(
                shouldTrigger = reject == null,
                autoEnableUltraClose = reject == null && med >= ultraCloseDbm,
                medianRssi = med,
                packetCount = count,
                senderKey = key,
                hasContactHash = hasHash,
                rejectReason = reject,
            )
            if (decision.shouldTrigger) {
                if (bestPassing == null || decision.medianRssi > bestPassing.medianRssi) {
                    bestPassing = decision
                }
            } else {
                if (bestRejected == null || decision.medianRssi > bestRejected.medianRssi) {
                    bestRejected = decision
                }
            }
        }

        return bestPassing ?: bestRejected!!
    }
}
