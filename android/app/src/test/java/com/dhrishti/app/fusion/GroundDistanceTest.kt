package com.dhrishti.app.fusion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GroundDistanceTest {

    // 6.0 x 4.5 mm sensor, 4.5 mm lens, portrait: vertical = long side -> VFOV 67.38°, tan(half) = 2/3.
    private val vfov = CameraFov.verticalFovDeg(6.0f, 4.5f, 4.5f, rotationDegrees = 90)
    private val g = GroundDistance(vfovDeg = vfov, cameraHeightMm = 1300)
    private val h = 640

    @Test
    fun vfovUsesTheOtherSideOfTheSensor() {
        assertEquals(67.38, vfov, 0.01)
        assertEquals(53.13, CameraFov.verticalFovDeg(6.0f, 4.5f, 4.5f, rotationDegrees = 0), 0.01)
    }

    @Test
    fun levelCameraFootBelowCenter() {
        // tan(angle) = 0.5 -> 1300 / 0.5 = 2600 mm. Row = h/2 * (1 + 0.5 / (2/3)) = 560.
        assertEquals(2600, g.estimateMm(560f, h, pitchDownDeg = 0.0))
    }

    @Test
    fun cameraTiltedDownSeesTheSameFloorPointHigherInTheImage() {
        // 10° down: the same 26.57° below horizontal is 16.57° below the image center.
        val row = (h / 2.0 * (1 + Math.tan(Math.toRadians(26.565 - 10.0)) / (2.0 / 3.0))).toFloat()
        assertEquals(2600.0, g.estimateMm(row, h, pitchDownDeg = 10.0)!!.toDouble(), 5.0)
        // Image center row = 10° below horizontal -> 1300 / tan 10° = 7373 mm.
        assertEquals(7373.0, g.estimateMm(h / 2f, h, pitchDownDeg = 10.0)!!.toDouble(), 5.0)
    }

    @Test
    fun atOrAboveTheHorizonIsUnknown() {
        assertNull(g.estimateMm(h / 2f, h, pitchDownDeg = 0.0))
        assertNull(g.estimateMm(0.4f * h, h, pitchDownDeg = 0.0))
    }

    @Test
    fun tooFarIsUnknown() {
        // 5° below horizontal -> ~14.9 m, past MAX_MM.
        val row = (h / 2.0 * (1 + Math.tan(Math.toRadians(5.0)) / (2.0 / 3.0))).toFloat()
        assertNull(g.estimateMm(row, h, pitchDownDeg = 0.0))
    }

    @Test
    fun boxCutOffAtTheImageBottomIsUnknown() {
        // The foot isn't visible: the real contact point is nearer than the box edge says.
        assertNull(g.estimateMm(0.99f * h, h, pitchDownDeg = 0.0))
        assertNull(g.estimateMm(h.toFloat(), h, pitchDownDeg = 0.0))
    }

    @Test
    fun onlyObjectsStandingOnTheFloor() {
        assertTrue(GroundDistance.standsOnFloor("person"))
        assertTrue(GroundDistance.standsOnFloor("chair"))
        assertFalse(GroundDistance.standsOnFloor("traffic light")) // on a pole: box bottom isn't the floor
        assertFalse(GroundDistance.standsOnFloor("backpack"))      // carried
    }

    // --- phone tilt from the gravity vector ------------------------------------------

    @Test
    fun uprightPhoneIsLevel() {
        assertEquals(0.0, PhoneTiltMath.pitchDownDeg(0f, 9.81f, 0f)!!, 0.01)
    }

    @Test
    fun topTiltedTowardTheWearerPointsTheCameraDown() {
        // Up vector in device coords: y = cos 10°, z = sin 10° (z = out of the screen).
        val a = Math.toRadians(10.0)
        assertEquals(10.0, PhoneTiltMath.pitchDownDeg(0f, (9.81 * Math.cos(a)).toFloat(), (9.81 * Math.sin(a)).toFloat())!!, 0.01)
        assertEquals(-10.0, PhoneTiltMath.pitchDownDeg(0f, (9.81 * Math.cos(a)).toFloat(), (-9.81 * Math.sin(a)).toFloat())!!, 0.01)
    }

    @Test
    fun notUprightPortraitIsUnknown() {
        val r = Math.toRadians(30.0)
        assertNull(PhoneTiltMath.pitchDownDeg((9.81 * Math.sin(r)).toFloat(), (9.81 * Math.cos(r)).toFloat(), 0f)) // rolled 30°
        assertNull(PhoneTiltMath.pitchDownDeg(0f, 0f, 9.81f))   // lying flat
        assertNull(PhoneTiltMath.pitchDownDeg(0f, -9.81f, 0f))  // upside down
        assertNull(PhoneTiltMath.pitchDownDeg(0f, 0f, 0f))      // no reading
    }
}
