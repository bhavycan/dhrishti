package com.dhrishti.app.detect

import com.dhrishti.app.ble.Zone
import com.dhrishti.app.fusion.FusedObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StabilityTrackerTest {

    private fun obj(label: String, dir: Zone, conf: Float = 0.9f, distance: Int? = null) = FusedObject(
        detection = Detection(0, label, conf, Box(0f, 0f, 1f, 1f)),
        direction = dir, sensorZones = emptySet(), distanceMm = distance,
    )

    @Test
    fun stableAfterThreeOfFiveFrames() {
        val t = StabilityTracker()
        assertTrue(t.update(listOf(obj("person", Zone.CENTER))).isEmpty())
        assertTrue(t.update(listOf(obj("person", Zone.CENTER))).isEmpty())
        assertEquals(1, t.update(listOf(obj("person", Zone.CENTER))).size)
    }

    @Test
    fun flickerCountsWithinWindow() {
        val t = StabilityTracker()
        t.update(listOf(obj("chair", Zone.LEFT)))
        t.update(emptyList())
        t.update(listOf(obj("chair", Zone.LEFT)))
        t.update(emptyList())
        assertEquals(1, t.update(listOf(obj("chair", Zone.LEFT))).size) // frames 1,3,5
        assertTrue(t.update(emptyList()).isEmpty())                       // absent now: not reported
    }

    @Test
    fun oldAppearancesFallOutOfWindow() {
        val t = StabilityTracker()
        repeat(3) { t.update(listOf(obj("dog", Zone.RIGHT))) }
        repeat(3) { t.update(emptyList()) }
        // window now: dog, -, -, -, + current
        assertTrue(t.update(listOf(obj("dog", Zone.RIGHT))).isEmpty())
    }

    @Test
    fun differentZoneIsADifferentTrack() {
        val t = StabilityTracker()
        t.update(listOf(obj("person", Zone.LEFT)))
        t.update(listOf(obj("person", Zone.LEFT)))
        assertTrue(t.update(listOf(obj("person", Zone.CENTER))).isEmpty())
    }

    @Test
    fun duplicatesInOneFrameCountOnceAndNearestIsReported() {
        val t = StabilityTracker()
        val frame = listOf(obj("person", Zone.CENTER, distance = 2000), obj("person", Zone.CENTER, distance = 900))
        t.update(frame)
        t.update(frame)
        val stable = t.update(frame)
        assertEquals(1, stable.size)
        assertEquals(900, stable[0].distanceMm)
    }

    @Test
    fun resetForgetsHistory() {
        val t = StabilityTracker()
        repeat(2) { t.update(listOf(obj("person", Zone.CENTER))) }
        t.reset()
        assertTrue(t.update(listOf(obj("person", Zone.CENTER))).isEmpty())
    }
}
