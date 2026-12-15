package com.th0rgal.razrairdrop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppleContinuityAirDropTest {

    private fun makeAirDropTlv(
        version: Int = 1,
        contactHashes: ByteArray = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x00, 0x00, 0x00, 0x00),
        leadingZerosOk: Boolean = true,
    ): ByteArray {
        val out = ByteArray(20)
        out[0] = 0x05 // AirDrop
        out[1] = 0x12 // len = 18
        if (!leadingZerosOk) {
            out[4] = 0x7F
        }
        out[10] = version.toByte()
        for (i in 0 until minOf(8, contactHashes.size)) {
            out[11 + i] = contactHashes[i]
        }
        out[19] = 0x00
        return out
    }

    @Test
    fun parseStandaloneShareSheetBeacon() {
        val tlv = makeAirDropTlv(version = 1)
        val beacon = AppleContinuityAirDrop.parseAirDropBeacon(tlv)
        assertNotNull(beacon)
        assertEquals(1, beacon!!.version)
        assertTrue(beacon.hasNonZeroContactHash)
        assertEquals(0, beacon.tlvOffset)
        assertEquals(8, beacon.hashFingerprint.length)
    }

    @Test
    fun parseCompoundContinuityFrameFindsEmbeddedAirDropTlv() {
        // Prefix with a Nearby Info (0x10) TLV: type=0x10, len=5, 5 payload bytes
        val nearbyInfo = byteArrayOf(0x10, 0x05, 0x01, 0x18, 0x22, 0x33, 0x44)
        val airdrop = makeAirDropTlv(version = 1)
        val compound = nearbyInfo + airdrop

        val beacon = AppleContinuityAirDrop.parseAirDropBeacon(compound)
        assertNotNull(beacon)
        assertEquals(nearbyInfo.size, beacon!!.tlvOffset)
        assertTrue(beacon.hasNonZeroContactHash)
    }

    @Test
    fun parseZeroHashAmbientBeaconMarksNoContactHash() {
        val tlv = makeAirDropTlv(version = 1, contactHashes = ByteArray(8))
        val beacon = AppleContinuityAirDrop.parseAirDropBeacon(tlv)
        assertNotNull(beacon)
        assertFalse(beacon!!.hasNonZeroContactHash)
        assertEquals("zero", beacon.hashFingerprint)
    }

    @Test
    fun parseRejectsNonAirDropOrMalformedFrames() {
        assertNull(AppleContinuityAirDrop.parseAirDropBeacon(null))
        assertNull(AppleContinuityAirDrop.parseAirDropBeacon(byteArrayOf(0x05, 0x12, 0x00)))
        assertNull(AppleContinuityAirDrop.parseAirDropBeacon(makeAirDropTlv(version = 0)))
        assertNull(AppleContinuityAirDrop.parseAirDropBeacon(makeAirDropTlv(leadingZerosOk = false)))
        // Pure Nearby Info frame (type 0x10)
        assertNull(AppleContinuityAirDrop.parseAirDropBeacon(byteArrayOf(0x10, 0x05, 1, 2, 3, 4, 5)))
    }

    @Test
    fun evaluateBurstTriggersOnlyForCloseActiveShareSheet() {
        val beacon = AppleContinuityAirDrop.parseAirDropBeacon(makeAirDropTlv())!!
        val samples = listOf(
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:01", -57, beacon, 100L),
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:01", -55, beacon, 400L),
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:01", -58, beacon, 700L),
        )
        val d = AppleContinuityAirDrop.evaluateBurst(samples, thresholdDbm = -60)
        assertTrue(d.shouldTrigger)
        assertFalse(d.autoEnableUltraClose)
        assertEquals(-57, d.medianRssi)
        assertEquals(3, d.packetCount)
        assertNull(d.rejectReason)
    }

    @Test
    fun evaluateBurstRejectsFarDeviceDespiteSingleMultipathSpike() {
        val beacon = AppleContinuityAirDrop.parseAirDropBeacon(makeAirDropTlv())!!
        val samples = listOf(
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:02", -54, beacon, 100L), // spike
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:02", -71, beacon, 350L),
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:02", -73, beacon, 600L),
        )
        val d = AppleContinuityAirDrop.evaluateBurst(samples, thresholdDbm = -60)
        assertFalse(d.shouldTrigger)
        assertEquals(-71, d.medianRssi)
        assertEquals("too_far", d.rejectReason)
    }

    @Test
    fun evaluateBurstRejectsZeroContactHashWhenStrict() {
        val ambient = AppleContinuityAirDrop.parseAirDropBeacon(makeAirDropTlv(contactHashes = ByteArray(8)))!!
        val samples = listOf(
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:03", -45, ambient, 100L),
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:03", -46, ambient, 300L),
        )
        val strict = AppleContinuityAirDrop.evaluateBurst(samples, thresholdDbm = -60, requireShareSheetHash = true)
        assertFalse(strict.shouldTrigger)
        assertEquals("zero_contact_hash", strict.rejectReason)

        val relaxed = AppleContinuityAirDrop.evaluateBurst(samples, thresholdDbm = -60, requireShareSheetHash = false)
        assertTrue(relaxed.shouldTrigger)
    }

    @Test
    fun evaluateBurstRejectsSingleStrayPacket() {
        val beacon = AppleContinuityAirDrop.parseAirDropBeacon(makeAirDropTlv())!!
        val samples = listOf(
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:04", -50, beacon, 100L),
        )
        val d = AppleContinuityAirDrop.evaluateBurst(samples, thresholdDbm = -60, minPackets = 2)
        assertFalse(d.shouldTrigger)
        assertEquals("insufficient_cadence", d.rejectReason)
    }

    @Test
    fun evaluateBurstFlagsUltraCloseForAutoEnable() {
        val beacon = AppleContinuityAirDrop.parseAirDropBeacon(makeAirDropTlv())!!
        val samples = listOf(
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:05", -44, beacon, 100L),
            AppleContinuityAirDrop.BurstSample("AA:BB:CC:DD:EE:05", -46, beacon, 300L),
        )
        val d = AppleContinuityAirDrop.evaluateBurst(samples, thresholdDbm = -60, ultraCloseDbm = -48)
        assertTrue(d.shouldTrigger)
        assertTrue(d.autoEnableUltraClose)
        assertEquals(-45, d.medianRssi)
    }

    @Test
    fun directShareShortcutIdRoundTripsMac() {
        val mac = "AA:bb:CC:11:22:33"
        val id = AirDropDirectShare.shortcutIdForMac(mac)
        assertEquals("airdrop_peer_aabbcc112233", id)
        assertEquals("aa:bb:cc:11:22:33", AirDropDirectShare.macFromShortcutId(id))
        assertNull(AirDropDirectShare.macFromShortcutId("other_prefix_aabbcc112233"))
        assertNull(AirDropDirectShare.macFromShortcutId("airdrop_peer_notamac"))
        assertNull(AirDropDirectShare.macFromShortcutId(null))
    }

    @Test
    fun directShareCleanDisplayNameStripsQuotesAndModelSuffix() {
        assertEquals(
            "iPhone 8 mất vân tay",
            AirDropDirectShare.cleanDisplayName("\"iPhone 8 mất vân tay\" (\"iPhone\")"),
        )
        assertEquals(
            "martin’s MacBook Pro",
            AirDropDirectShare.cleanDisplayName("\"martin’s MacBook Pro\" (\"MacBook Pro\")"),
        )
        assertEquals(
            "martin’s MacBook Pro",
            AirDropDirectShare.cleanDisplayName("martin’s MacBook Pro"),
        )
    }
}
