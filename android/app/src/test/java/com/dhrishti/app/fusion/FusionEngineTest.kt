package com.dhrishti.app.fusion

import com.dhrishti.app.ble.GroundStatus
import com.dhrishti.app.ble.Posture
import com.dhrishti.app.ble.SensorPacket
import com.dhrishti.app.ble.Zone
import com.dhrishti.app.detect.Box
import com.dhrishti.app.detect.Detection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FusionEngineTest {

    private fun packet(left: Int = 0, center: Int = 0, right: Int = 0, fwdValid: Boolean = true) = SensorPacket(
        seq = 0, fwdValid = fwdValid, downValid = true, mpuValid = true, groundPaused = false, walking = false,
        groundStatus = GroundStatus.NORMAL, leftMm = left, centerMm = center, rightMm = right,
        groundRawMm = 1600, groundAvgMm = 1600, posture = Posture.STANDING, fwdAgeMs = 0, angleDeg = 0f, espMillis = 0,
    )

    private fun det(label: String, x1: Float, x2: Float, w: Int = 300) =
        Detection(classId = 0, label = label, confidence = 0.9f, box = Box(x1 * w, 100f, x2 * w, 200f))

    // --- camera FOV --------------------------------------------------------------

    @Test
    fun hfovUsesLongSideInLandscapeAndShortSideInPortrait() {
        // 6.0 x 4.5 mm sensor, 4.5 mm lens.
        assertEquals(67.38, CameraFov.horizontalFovDeg(6.0f, 4.5f, 4.5f, rotationDegrees = 0), 0.01)
        assertEquals(53.13, CameraFov.horizontalFovDeg(6.0f, 4.5f, 4.5f, rotationDegrees = 90), 0.01)
        assertEquals(53.13, CameraFov.horizontalFovDeg(6.0f, 4.5f, 4.5f, rotationDegrees = 270), 0.01)
        assertEquals(67.38, CameraFov.horizontalFovDeg(6.0f, 4.5f, 4.5f, rotationDegrees = 180), 0.01)
    }

    // --- sensor coverage geometry --------------------------------------------------

    @Test
    fun sensorCoversMiddle83PercentInPortrait() {
        val g = SensorGeometry(cameraHfovDeg = 53.0)
        val cov = g.coverage
        assertEquals(0.0846, cov.start.toDouble(), 0.001)
        assertEquals(0.9154, cov.endInclusive.toDouble(), 0.001)
        assertEquals(0.831, (cov.endInclusive - cov.start).toDouble(), 0.002)
    }

    @Test
    fun zoneSplitIsThreeTwoThreeColumns() {
        val g = SensorGeometry(cameraHfovDeg = 53.0)
        assertEquals(0.0846, g.zoneRange(Zone.LEFT).start.toDouble(), 0.001)
        assertEquals(0.3962, g.zoneRange(Zone.LEFT).endInclusive.toDouble(), 0.001)
        assertEquals(0.3962, g.zoneRange(Zone.CENTER).start.toDouble(), 0.001)
        assertEquals(0.6038, g.zoneRange(Zone.CENTER).endInclusive.toDouble(), 0.001)
        assertEquals(0.6038, g.zoneRange(Zone.RIGHT).start.toDouble(), 0.001)
        assertEquals(0.9154, g.zoneRange(Zone.RIGHT).endInclusive.toDouble(), 0.001)
    }

    @Test
    fun offsetShiftsCoverage() {
        val g = SensorGeometry(cameraHfovDeg = 53.0, sensorXOffset = 0.05f)
        assertEquals(0.1346, g.coverage.start.toDouble(), 0.001)
    }

    @Test
    fun coverageIsClippedToImageWhenSensorIsWiderThanCamera() {
        val g = SensorGeometry(cameraHfovDeg = 40.0)
        assertEquals(0.0, g.coverage.start.toDouble(), 1e-6)
        assertEquals(1.0, g.coverage.endInclusive.toDouble(), 1e-6)
    }

    // --- direction -------------------------------------------------------------------

    @Test
    fun directionFromBoxCenterThirds() {
        assertEquals(Zone.LEFT, FusionEngine.directionOf(0.10f, 0.30f))     // cx 0.20
        assertEquals(Zone.CENTER, FusionEngine.directionOf(0.30f, 0.50f))   // cx 0.40
        assertEquals(Zone.CENTER, FusionEngine.directionOf(0.50f, 0.80f))   // cx 0.65
        assertEquals(Zone.RIGHT, FusionEngine.directionOf(0.60f, 0.90f))    // cx 0.75
    }

    // --- fusion ------------------------------------------------------------------------

    private val engine = FusionEngine(SensorGeometry(cameraHfovDeg = 53.0))

    @Test
    fun distanceIsMinimumOfOverlappedSensorZones() {
        // Box spans x 0.30..0.70: overlaps LEFT, CENTER and RIGHT zones.
        val fused = engine.fuse(listOf(det("chair", 0.30f, 0.70f)), 300, 400, packet(left = 1800, center = 1200, right = 900))
        val o = fused.single()
        assertEquals(Zone.CENTER, o.direction)
        assertEquals(setOf(Zone.LEFT, Zone.CENTER, Zone.RIGHT), o.sensorZones)
        assertEquals(900, o.distanceMm)
    }

    @Test
    fun zonesWithoutReadingsAreIgnoredForDistance() {
        val fused = engine.fuse(listOf(det("chair", 0.45f, 0.55f)), 300, 400, packet(left = 500, center = 0, right = 0))
        val o = fused.single()
        assertEquals(setOf(Zone.CENTER), o.sensorZones)
        assertNull(o.distanceMm)
    }

    @Test
    fun boxOutsideSensorCoverageHasUnknownDistance() {
        val fused = engine.fuse(listOf(det("dog", 0.00f, 0.08f)), 300, 400, packet(left = 700, center = 700, right = 700))
        val o = fused.single()
        assertEquals(Zone.LEFT, o.direction)
        assertTrue(o.sensorZones.isEmpty())
        assertNull(o.distanceMm)
    }

    @Test
    fun noPacketMeansUnknownDistanceButZonesStillMapped() {
        val o = engine.fuse(listOf(det("person", 0.45f, 0.55f)), 300, 400, null).single()
        assertEquals(setOf(Zone.CENTER), o.sensorZones)
        assertNull(o.distanceMm)
    }

    @Test
    fun invalidForwardDataMeansUnknownDistance() {
        val o = engine.fuse(listOf(det("person", 0.45f, 0.55f)), 300, 400, packet(center = 800, fwdValid = false)).single()
        assertNull(o.distanceMm)
    }

    // --- camera-only distance (fallback) --------------------------------------------------

    /** 6.0 x 4.5 mm sensor, 4.5 mm lens in portrait: tan(VFOV/2) = 2/3. Image 300 x 400. */
    private val camEngine = FusionEngine(
        SensorGeometry(cameraHfovDeg = 53.0),
        GroundDistance(vfovDeg = CameraFov.verticalFovDeg(6.0f, 4.5f, 4.5f, 90), cameraHeightMm = 1300),
    )

    /** Box whose bottom is at image row 350: tan(angle) = 0.75 * 2/3 = 0.5 -> 2600 mm at level. */
    private fun footDet(label: String, x1: Float, x2: Float) =
        Detection(classId = 0, label = label, confidence = 0.9f, box = Box(x1 * 300, 150f, x2 * 300, 350f))

    @Test
    fun sensorDistanceWinsOverCamera() {
        val o = camEngine.fuse(listOf(footDet("person", 0.45f, 0.55f)), 300, 400, packet(center = 1800), pitchDownDeg = 0.0).single()
        assertEquals(1800, o.distanceMm)
        assertFalse(o.distanceFromCamera)
    }

    @Test
    fun cameraEstimatesWhenTheSensorHasNoDistance() {
        // Outside the sensor's coverage.
        val edge = camEngine.fuse(listOf(footDet("person", 0.00f, 0.08f)), 300, 400, packet(left = 700), pitchDownDeg = 0.0).single()
        assertEquals(2600, edge.distanceMm)
        assertTrue(edge.distanceFromCamera)
        // Sensor disconnected.
        val noSensor = camEngine.fuse(listOf(footDet("chair", 0.45f, 0.55f)), 300, 400, null, pitchDownDeg = 0.0).single()
        assertEquals(2600, noSensor.distanceMm)
        assertTrue(noSensor.distanceFromCamera)
    }

    @Test
    fun noCameraEstimateWithoutTiltOrForObjectsOffTheFloor() {
        assertNull(camEngine.fuse(listOf(footDet("person", 0.45f, 0.55f)), 300, 400, null, pitchDownDeg = null).single().distanceMm)
        val light = camEngine.fuse(listOf(footDet("traffic light", 0.45f, 0.55f)), 300, 400, null, pitchDownDeg = 0.0).single()
        assertNull(light.distanceMm)
        assertFalse(light.distanceFromCamera)
    }

    // --- path relevance ------------------------------------------------------------------

    @Test
    fun centerObjectsAlwaysRelevant() {
        val o = engine.fuse(listOf(det("chair", 0.45f, 0.55f)), 300, 400, null).single()
        assertTrue(FusionEngine.isPathRelevant(o))
    }

    @Test
    fun sideObjectsRelevantWhenCloseOrPersonOrVehicle() {
        val farChair = engine.fuse(listOf(det("chair", 0.10f, 0.30f)), 300, 400, packet(left = 2500)).single()
        val nearChair = engine.fuse(listOf(det("chair", 0.10f, 0.30f)), 300, 400, packet(left = 1500)).single()
        val unknownChair = engine.fuse(listOf(det("chair", 0.10f, 0.30f)), 300, 400, null).single()
        val farPerson = engine.fuse(listOf(det("person", 0.10f, 0.30f)), 300, 400, packet(left = 3000)).single()
        val car = engine.fuse(listOf(det("car", 0.70f, 0.95f)), 300, 400, null).single()
        assertFalse(FusionEngine.isPathRelevant(farChair))
        assertTrue(FusionEngine.isPathRelevant(nearChair))
        assertFalse(FusionEngine.isPathRelevant(unknownChair))
        assertTrue(FusionEngine.isPathRelevant(farPerson))
        assertTrue(FusionEngine.isPathRelevant(car))
    }
}
