package com.dhrishti.app.audio

import com.dhrishti.app.ble.GroundStatus
import com.dhrishti.app.ble.Posture
import com.dhrishti.app.ble.SensorPacket
import com.dhrishti.app.ble.Zone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ToneTest {

    // ------------------------------------------------------------------ bands

    @Test
    fun bandsMatchPlanTable() {
        assertEquals(ToneBand.SILENT, ToneBand.forDistance(null))
        assertEquals(ToneBand.SILENT, ToneBand.forDistance(2001))
        assertEquals(ToneBand.SLOW, ToneBand.forDistance(2000))
        assertEquals(ToneBand.SLOW, ToneBand.forDistance(1201))
        assertEquals(ToneBand.MEDIUM, ToneBand.forDistance(1200))
        assertEquals(ToneBand.MEDIUM, ToneBand.forDistance(601))
        assertEquals(ToneBand.FAST, ToneBand.forDistance(600))
        assertEquals(ToneBand.FAST, ToneBand.forDistance(300))
        assertEquals(ToneBand.CONTINUOUS, ToneBand.forDistance(299))
        assertEquals(800L, ToneBand.SLOW.periodMs)
        assertEquals(350L, ToneBand.MEDIUM.periodMs)
        assertEquals(150L, ToneBand.FAST.periodMs)
    }

    // ------------------------------------------------------------------ target from packet

    private fun packet(left: Int = 0, center: Int = 0, right: Int = 0, fwdValid: Boolean = true) = SensorPacket(
        seq = 0, fwdValid = fwdValid, downValid = true, mpuValid = true, groundPaused = false, walking = false,
        groundStatus = GroundStatus.NORMAL, leftMm = left, centerMm = center, rightMm = right,
        groundRawMm = 1600, groundAvgMm = 1600, posture = Posture.STANDING, fwdAgeMs = 0, angleDeg = 0f, espMillis = 0,
    )

    @Test
    fun targetIsNearestValidZone() {
        val t = ToneTarget.from(packet(left = 1500, center = 0, right = 700))!!
        assertEquals(Zone.RIGHT, t.zone)
        assertEquals(ToneBand.MEDIUM, t.band)
        assertEquals(ToneTarget.FREQ_NORMAL_HZ, t.freqHz, 0f)
    }

    @Test
    fun closeTargetUsesHigherPitch() {
        assertEquals(ToneTarget.FREQ_NEAR_HZ, ToneTarget.from(packet(center = 500))!!.freqHz, 0f)
    }

    @Test
    fun noTargetWithoutReadingsOrWhenStale() {
        assertNull(ToneTarget.from(packet()))
        assertNull(ToneTarget.from(packet(center = 500, fwdValid = false)))
        assertNull(ToneTarget.from(null))
    }

    @Test
    fun panFollowsZone() {
        assertEquals(1f to 0f, ToneTarget.pan(Zone.LEFT))
        assertEquals(1f to 1f, ToneTarget.pan(Zone.CENTER))
        assertEquals(0f to 1f, ToneTarget.pan(Zone.RIGHT))
    }

    // ------------------------------------------------------------------ beep timing

    @Test
    fun beepsAtBandPeriod() {
        val p = BeepPlanner()
        p.update(ToneBand.SLOW)
        assertTrue(p.beepDue(0))        // first beep immediately (closer than silent)
        assertFalse(p.beepDue(799))
        assertTrue(p.beepDue(800))
        assertFalse(p.beepDue(1000))
    }

    @Test
    fun closerBandBeepsImmediately() {
        val p = BeepPlanner()
        p.update(ToneBand.SLOW)
        assertTrue(p.beepDue(0))
        p.update(ToneBand.FAST)         // 100 ms later the obstacle is much closer
        assertTrue(p.beepDue(100))      // no waiting for the 800 ms period
        assertFalse(p.beepDue(200))
        assertTrue(p.beepDue(250))
    }

    @Test
    fun fartherBandJustLengthensNextGap() {
        val p = BeepPlanner()
        p.update(ToneBand.FAST)
        assertTrue(p.beepDue(0))
        p.update(ToneBand.SLOW)
        assertFalse(p.beepDue(150))
        assertFalse(p.beepDue(799))
        assertTrue(p.beepDue(800))
    }

    @Test
    fun silentAndContinuousNeverScheduleBeeps() {
        val p = BeepPlanner()
        p.update(ToneBand.SILENT)
        assertFalse(p.beepDue(0))
        p.update(ToneBand.CONTINUOUS)
        assertFalse(p.beepDue(10_000))
    }

    @Test
    fun sameBandUpdatesDoNotRestartTimer() {
        val p = BeepPlanner()
        p.update(ToneBand.MEDIUM)
        assertTrue(p.beepDue(0))
        repeat(10) { p.update(ToneBand.MEDIUM) }
        assertFalse(p.beepDue(100))
    }

    // ------------------------------------------------------------------ synthesis

    private val rate = 48_000

    private fun render(s: ToneSynth, ms: Int): ShortArray {
        val frames = rate * ms / 1000
        val buf = ShortArray(frames * 2)
        s.render(buf, frames)
        return buf
    }

    private fun peak(buf: ShortArray, channel: Int, fromFrame: Int = 0, toFrame: Int = buf.size / 2): Int =
        (fromFrame until toFrame).maxOf { abs(buf[it * 2 + channel].toInt()) }

    @Test
    fun silenceByDefault() {
        val buf = render(ToneSynth(rate), 20)
        assertEquals(0, peak(buf, 0))
        assertEquals(0, peak(buf, 1))
    }

    @Test
    fun beepFadesInWithoutClickAndEnds() {
        val s = ToneSynth(rate)
        s.startBeep(880f, 1f, 1f, durationMs = 60)
        val buf = render(s, 100)
        assertTrue("first sample must be ~0 (no click)", abs(buf[0].toInt()) < 200)
        assertTrue(peak(buf, 0, rate * 20 / 1000, rate * 40 / 1000) > ToneSynth.AMPLITUDE * 0.9)
        assertEquals(0, peak(buf, 0, rate * 75 / 1000))  // after beep + fade
    }

    @Test
    fun leftPanSilencesRightChannel() {
        val s = ToneSynth(rate)
        s.startBeep(880f, 1f, 0f, durationMs = 60)
        val buf = render(s, 60)
        assertTrue(peak(buf, 0) > 1000)
        assertEquals(0, peak(buf, 1))
    }

    @Test
    fun duckingHalvesVolume() {
        val normal = ToneSynth(rate).apply { startBeep(880f, 1f, 1f, 60) }
        val ducked = ToneSynth(rate).apply { ducked = true; startBeep(880f, 1f, 1f, 60) }
        val a = peak(render(normal, 60), 0)
        val b = peak(render(ducked, 60), 0)
        assertEquals(0.5, b.toDouble() / a, 0.05)
    }

    @Test
    fun continuousToneHoldsUntilStopped() {
        val s = ToneSynth(rate)
        s.setContinuous(true, 1200f, 1f, 1f)
        val on = render(s, 500)
        assertTrue(peak(on, 0, rate * 400 / 1000) > ToneSynth.AMPLITUDE * 0.9)
        s.setContinuous(false, 1200f, 1f, 1f)
        val off = render(s, 50)
        assertEquals(0, peak(off, 0, rate * 20 / 1000))
    }

    @Test
    fun hazardIsLowDoubleToneInBothEars() {
        val s = ToneSynth(rate)
        s.startHazard()
        val buf = render(s, ToneSynth.HAZARD_TOTAL_MS + 20)
        val ms = { m: Int -> rate * m / 1000 }
        assertTrue(peak(buf, 0, ms(30), ms(90)) > 1000)           // first tone
        assertTrue(peak(buf, 1, ms(30), ms(90)) > 1000)
        assertEquals(0, peak(buf, 0, ms(135), ms(195)))           // gap
        assertTrue(peak(buf, 0, ms(230), ms(290)) > 1000)          // second tone
        assertEquals(0, peak(buf, 0, ms(ToneSynth.HAZARD_TOTAL_MS + 10)))
    }
}
