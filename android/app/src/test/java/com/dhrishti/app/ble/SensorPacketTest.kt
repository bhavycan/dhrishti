package com.dhrishti.app.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorPacketTest {

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    // Built by hand from the table in DHRISHTI_PLAN.md §6.3 (little-endian).
    private val known = bytes(
        0x01,             // version 1
        0xFE,             // seq 254
        0x15,             // flags: fwdValid | mpuValid | walking
        0x02,             // groundStatus DROP
        0x58, 0x02,       // leftMm 600
        0xD2, 0x04,       // centerMm 1234
        0x00, 0x00,       // rightMm 0 (no reading)
        0x08, 0x07,       // groundRawMm 1800
        0xEF, 0x06,       // groundAvgMm 1775
        0x01,             // posture FORWARD
        0x07,             // fwdAge 7 x 10 ms
        0x85, 0xFF,       // angle -123 -> -12.3 deg
        0xEF, 0xBE,       // espMillis 0xBEEF
    )

    @Test
    fun parsesKnownPacket() {
        val result = SensorPacket.parse(known)
        assertTrue("expected Ok, got $result", result is SensorPacket.ParseResult.Ok)
        val p = (result as SensorPacket.ParseResult.Ok).packet

        assertEquals(254, p.seq)
        assertTrue(p.fwdValid)
        assertFalse(p.downValid)
        assertTrue(p.mpuValid)
        assertFalse(p.groundPaused)
        assertTrue(p.walking)
        assertEquals(GroundStatus.DROP, p.groundStatus)
        assertEquals(600, p.leftMm)
        assertEquals(1234, p.centerMm)
        assertEquals(0, p.rightMm)
        assertEquals(1800, p.groundRawMm)
        assertEquals(1775, p.groundAvgMm)
        assertEquals(Posture.FORWARD, p.posture)
        assertEquals(70, p.fwdAgeMs)
        assertEquals(-12.3f, p.angleDeg, 0.0001f)
        assertEquals(0xBEEF, p.espMillis)
    }

    @Test
    fun unsignedFieldsAboveSignedRange() {
        val b = known.copyOf()
        b[4] = 0xA0.toByte(); b[5] = 0x0F    // leftMm 4000
        b[15] = 0xFF.toByte()                // fwdAge capped 255 -> 2550 ms
        val p = (SensorPacket.parse(b) as SensorPacket.ParseResult.Ok).packet
        assertEquals(4000, p.leftMm)
        assertEquals(2550, p.fwdAgeMs)
    }

    @Test
    fun allFlagsAndGroundPaused() {
        val b = known.copyOf()
        b[2] = 0x1F
        b[3] = 0x03
        val p = (SensorPacket.parse(b) as SensorPacket.ParseResult.Ok).packet
        assertTrue(p.fwdValid && p.downValid && p.mpuValid && p.groundPaused && p.walking)
        assertEquals(GroundStatus.PAUSED, p.groundStatus)
    }

    @Test
    fun groundObstacleCode() {
        val b = known.copyOf()
        b[3] = 6 // GROUND_OBSTACLE in packet.h
        val p = (SensorPacket.parse(b) as SensorPacket.ParseResult.Ok).packet
        assertEquals(GroundStatus.OBSTACLE, p.groundStatus)
    }

    @Test
    fun unknownEnumCodesMapToUnknown() {
        val b = known.copyOf()
        b[3] = 9
        b[14] = 7
        val p = (SensorPacket.parse(b) as SensorPacket.ParseResult.Ok).packet
        assertEquals(GroundStatus.UNKNOWN, p.groundStatus)
        assertEquals(Posture.UNKNOWN, p.posture)
    }

    @Test
    fun versionMismatchIsReported() {
        val b = known.copyOf()
        b[0] = 2
        assertEquals(SensorPacket.ParseResult.VersionMismatch(2), SensorPacket.parse(b))
    }

    @Test
    fun shortPacketIsRejected() {
        assertEquals(SensorPacket.ParseResult.TooShort(19), SensorPacket.parse(known.copyOf(19)))
        assertEquals(SensorPacket.ParseResult.TooShort(0), SensorPacket.parse(ByteArray(0)))
    }

    @Test
    fun shortPacketWithWrongVersionIsTooShort() {
        // Length is checked first: a truncated packet can't be trusted at all.
        assertEquals(SensorPacket.ParseResult.TooShort(1), SensorPacket.parse(bytes(0x02)))
    }

    @Test
    fun longerPacketIsParsedByPrefix() {
        val b = known.copyOf(24)
        assertTrue(SensorPacket.parse(b) is SensorPacket.ParseResult.Ok)
    }

    @Test
    fun zoneDistancesTreatZeroAsNoReading() {
        val p = (SensorPacket.parse(known) as SensorPacket.ParseResult.Ok).packet
        assertEquals(600, p.zoneMm(Zone.LEFT))
        assertEquals(1234, p.zoneMm(Zone.CENTER))
        assertEquals(null, p.zoneMm(Zone.RIGHT))
    }

    @Test
    fun zoneDistancesAreNullWhenForwardInvalid() {
        val b = known.copyOf()
        b[2] = 0x00
        val p = (SensorPacket.parse(b) as SensorPacket.ParseResult.Ok).packet
        assertEquals(null, p.zoneMm(Zone.LEFT))
        assertEquals(null, p.zoneMm(Zone.CENTER))
    }
}
