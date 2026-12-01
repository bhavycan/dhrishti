package com.dhrishti.app.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorStateTest {

    private val packet = SensorPacket(
        seq = 1, fwdValid = true, downValid = true, mpuValid = true,
        groundPaused = false, walking = false, groundStatus = GroundStatus.NORMAL,
        leftMm = 0, centerMm = 1000, rightMm = 0, groundRawMm = 1600, groundAvgMm = 1600,
        posture = Posture.STANDING, fwdAgeMs = 30, angleDeg = 0f, espMillis = 0,
    )

    @Test
    fun noPacketIsStale() {
        val s = SensorState(link = LinkState.CONNECTED, packet = null, receivedAtMs = 0)
        assertTrue(s.isStale(nowMs = 100))
    }

    @Test
    fun freshPacketIsNotStale() {
        val s = SensorState(link = LinkState.CONNECTED, packet = packet, receivedAtMs = 1_000)
        assertFalse(s.isStale(nowMs = 1_000))
        assertFalse(s.isStale(nowMs = 1_000 + SensorState.STALE_MS))
    }

    @Test
    fun packetOlderThan500msIsStale() {
        val s = SensorState(link = LinkState.CONNECTED, packet = packet, receivedAtMs = 1_000)
        assertTrue(s.isStale(nowMs = 1_000 + SensorState.STALE_MS + 1))
    }

    @Test
    fun disconnectedIsStaleEvenWithRecentPacket() {
        val s = SensorState(link = LinkState.SCANNING, packet = packet, receivedAtMs = 1_000)
        assertTrue(s.isStale(nowMs = 1_010))
    }
}
