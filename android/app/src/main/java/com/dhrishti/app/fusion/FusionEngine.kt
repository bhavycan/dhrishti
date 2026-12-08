package com.dhrishti.app.fusion

import com.dhrishti.app.ble.SensorPacket
import com.dhrishti.app.ble.Zone
import com.dhrishti.app.detect.Detection
import kotlin.math.atan
import kotlin.math.tan

object CameraFov {
    /**
     * Horizontal FOV of the upright image. The sensor's long side is horizontal in
     * landscape (rotation 0/180); with the phone in portrait (rotation 90/270) the
     * image's horizontal axis is the sensor's short side.
     */
    fun horizontalFovDeg(sensorWidthMm: Float, sensorHeightMm: Float, focalMm: Float, rotationDegrees: Int): Double {
        val side = if (rotationDegrees % 180 == 0) sensorWidthMm else sensorHeightMm
        return Math.toDegrees(2.0 * atan(side / (2.0 * focalMm)))
    }

    /** Vertical FOV of the upright image: the other side of the sensor. */
    fun verticalFovDeg(sensorWidthMm: Float, sensorHeightMm: Float, focalMm: Float, rotationDegrees: Int): Double =
        horizontalFovDeg(sensorWidthMm, sensorHeightMm, focalMm, rotationDegrees + 90)

    /** Plan §7.5: S20 FE main camera in portrait, if the runtime value is unavailable. */
    const val DEFAULT_PORTRAIT_HFOV_DEG = 53.0

    /** The same camera's vertical FOV in portrait (4:3: 2 atan(tan 26.5° x 4/3) = 67.2°). */
    const val DEFAULT_PORTRAIT_VFOV_DEG = 67.2
}

/**
 * Where the VL53L5CX's left/center/right zones fall in the camera image (plan §7.5).
 *
 * Both the camera and the 8x8 SPAD array are flat sensors behind a lens, so zone
 * columns are equally spaced in tan(angle), which maps linearly to image x.
 * Ranges are normalized image x (0 = left edge, 1 = right edge), clipped to the image.
 */
class SensorGeometry(
    val cameraHfovDeg: Double,
    sensorHfovDeg: Double = SENSOR_HFOV_DEG,
    /** Mounting misalignment as a fraction of image width (tuned in the field test). */
    sensorXOffset: Float = 0f,
) {
    private val ranges: Map<Zone, ClosedFloatingPointRange<Float>>
    val coverage: ClosedFloatingPointRange<Float>

    init {
        val t = tan(Math.toRadians(sensorHfovDeg / 2))
        val c = tan(Math.toRadians(cameraHfovDeg / 2))
        fun x(col: Int): Float {
            val tanAngle = -t + col * (2 * t / 8)
            return (0.5 + tanAngle / (2 * c) + sensorXOffset).toFloat().coerceIn(0f, 1f)
        }
        ranges = mapOf(
            Zone.LEFT to x(0)..x(3),
            Zone.CENTER to x(3)..x(5),
            Zone.RIGHT to x(5)..x(8),
        )
        coverage = x(0)..x(8)
    }

    fun zoneRange(zone: Zone): ClosedFloatingPointRange<Float> = ranges.getValue(zone)

    companion object {
        const val SENSOR_HFOV_DEG = 45.0
    }
}

/** A detection with where it is and, if known, how far. */
data class FusedObject(
    val detection: Detection,
    val direction: Zone,
    /** Forward-sensor zones the box overlaps. */
    val sensorZones: Set<Zone>,
    /**
     * Minimum valid distance among [sensorZones]; if the sensor has none, the camera-only
     * floor estimate ([GroundDistance]) for objects standing on the floor; else null.
     * Never guessed from box size.
     */
    val distanceMm: Int?,
    /** [distanceMm] is the camera estimate, not a sensor measurement. */
    val distanceFromCamera: Boolean = false,
) {
    val label: String get() = detection.label
}

class FusionEngine(
    @Volatile var geometry: SensorGeometry,
    @Volatile var ground: GroundDistance = GroundDistance(CameraFov.DEFAULT_PORTRAIT_VFOV_DEG),
) {

    /**
     * @param packet a *fresh* sensor packet, or null if the sensor is stale/disconnected.
     * @param pitchDownDeg the phone camera's tilt below horizontal; null = unknown, no camera estimate.
     */
    fun fuse(
        detections: List<Detection>,
        imageWidth: Int,
        imageHeight: Int,
        packet: SensorPacket?,
        pitchDownDeg: Double? = null,
    ): List<FusedObject> {
        val g = geometry
        val gd = ground
        val w = imageWidth.toFloat()
        return detections.map { d ->
            val x1 = d.box.left / w
            val x2 = d.box.right / w
            val zones = Zone.entries.filterTo(mutableSetOf()) { z ->
                val r = g.zoneRange(z)
                minOf(x2, r.endInclusive) - maxOf(x1, r.start) > 0f
            }
            val sensorMm = packet?.let { p -> zones.mapNotNull { p.zoneMm(it) }.minOrNull() }
            // The sensor measures; the camera only fills in where it has nothing.
            val cameraMm = if (sensorMm == null && pitchDownDeg != null && GroundDistance.standsOnFloor(d.label)) {
                gd.estimateMm(d.box.bottom, imageHeight, pitchDownDeg)
            } else {
                null
            }
            FusedObject(d, directionOf(x1, x2), zones, sensorMm ?: cameraMm, distanceFromCamera = cameraMm != null)
        }
    }

    companion object {
        /** Path-relevance distance for objects to the side (plan §7.5). */
        const val SIDE_RELEVANT_MM = 2000

        /** Announced on the side at any distance. */
        val ALWAYS_RELEVANT = setOf("person", "bicycle", "car", "motorcycle", "bus", "truck", "train")

        /** Box center x (normalized): < 1/3 LEFT, 1/3..2/3 CENTER, > 2/3 RIGHT. */
        fun directionOf(x1: Float, x2: Float): Zone {
            val cx = (x1 + x2) / 2f
            return when {
                cx < 1f / 3f -> Zone.LEFT
                cx > 2f / 3f -> Zone.RIGHT
                else -> Zone.CENTER
            }
        }

        fun isPathRelevant(o: FusedObject): Boolean =
            o.direction == Zone.CENTER ||
                o.label in ALWAYS_RELEVANT ||
                (o.distanceMm != null && o.distanceMm < SIDE_RELEVANT_MM)
    }
}
