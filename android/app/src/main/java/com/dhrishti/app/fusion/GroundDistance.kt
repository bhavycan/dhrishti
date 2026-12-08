package com.dhrishti.app.fusion

import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Camera-only distance to an object standing on the floor (no sensor needed).
 *
 * The camera is at a known height and its tilt is known (the phone's own gravity
 * sensor, [PhoneTiltMath]). The bottom edge of a YOLO box is where the object touches
 * the floor; its image row gives the angle below horizontal, so
 * `distance along the floor = height / tan(angle)`.
 *
 * Only a fallback for when the forward sensor has no distance for the object (outside
 * its middle ~83% of the image, or the unit disconnected): the sensor measures, this
 * estimates. Wrong for overhanging objects, on slopes and stairs, and if the camera
 * height is off (10% height error = 10% distance error).
 */
class GroundDistance(
    /** Vertical FOV of the upright image (portrait: the sensor's long side). */
    val vfovDeg: Double,
    val cameraHeightMm: Int = DEFAULT_CAMERA_HEIGHT_MM,
) {
    private val tanHalf = tan(Math.toRadians(vfovDeg / 2))

    /**
     * @param boxBottomPx bottom edge of the box, in pixels of the upright image.
     * @param pitchDownDeg camera tilt below horizontal (negative = up).
     * @return distance along the floor in mm, or null if it can't be estimated.
     */
    fun estimateMm(boxBottomPx: Float, imageHeight: Int, pitchDownDeg: Double): Int? {
        if (imageHeight <= 0) return null
        // Box reaching the image bottom: the foot is cut off, the real contact point is nearer.
        if (boxBottomPx >= imageHeight * CUT_OFF_FRACTION) return null
        val fromCenter = (boxBottomPx - imageHeight / 2f) / (imageHeight / 2f) // -1 top .. +1 bottom
        val belowHorizontalDeg = pitchDownDeg + Math.toDegrees(atan(fromCenter * tanHalf))
        if (belowHorizontalDeg < MIN_ANGLE_DEG) return null // at/above the horizon, or too far to be useful
        val mm = cameraHeightMm / tan(Math.toRadians(belowHorizontalDeg))
        return if (mm > MAX_MM) null else mm.roundToInt()
    }

    companion object {
        /** Phone in the chest mount (plan §1: ~1.3 m). Tune for the wearer. */
        const val DEFAULT_CAMERA_HEIGHT_MM = 1300
        /** Beyond this a pixel or a degree of tilt changes the result by metres. */
        const val MAX_MM = 8000
        const val MIN_ANGLE_DEG = 2.0
        const val CUT_OFF_FRACTION = 0.98f

        /** Announced classes whose box bottom is on the floor (not on a pole, not carried). */
        private val ON_FLOOR = setOf(
            "person", "bicycle", "car", "motorcycle", "bus", "truck", "train",
            "fire hydrant", "bench", "dog", "cow", "horse", "cat",
            "chair", "couch", "bed", "dining table", "potted plant", "toilet", "suitcase",
        )

        fun standsOnFloor(label: String) = label in ON_FLOOR
    }
}

/** Camera tilt from the phone's gravity vector (portrait mount, rear camera forward). */
object PhoneTiltMath {
    /** Sideways tilt beyond this: the image rows aren't vertical enough to use. */
    const val MAX_ROLL_DEG = 20.0
    const val MAX_PITCH_DEG = 45.0

    /**
     * @param x,y,z gravity sensor reading (points up) in device coordinates:
     *   x right, y toward the top edge, z out of the screen (the camera looks along -z).
     * @return how far the camera points below horizontal, degrees; null if the phone
     *   isn't upright in portrait.
     */
    fun pitchDownDeg(x: Float, y: Float, z: Float): Double? {
        if (y <= 0f) return null // flat or upside down
        if (abs(Math.toDegrees(atan2(x.toDouble(), y.toDouble()))) > MAX_ROLL_DEG) return null
        val pitch = Math.toDegrees(atan2(z.toDouble(), hypot(x.toDouble(), y.toDouble())))
        return if (abs(pitch) > MAX_PITCH_DEG) null else pitch
    }
}
