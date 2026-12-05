package com.dhrishti.app.stairs

import com.dhrishti.app.ble.ForwardProfile
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One frame's verdict.
 * @param points rows used; [slopeDeg] = how steeply the surface rises (+) ahead;
 *   [rmsMm] = how far the points sit from that straight line (a jump = large).
 */
data class StairAnalysis(
    val points: Int,
    val slopeDeg: Double?,
    val rmsMm: Double?,
    val stairsUp: Boolean,
)

/**
 * Stairs (or a steep ramp) going up, from the forward sensor's vertical profile.
 *
 * Each row's distance + its angle + the wearer's lean gives a point (distance ahead,
 * height) of the surface straight ahead. Stairs going up make those points rise
 * steadily, about 25-40 degrees; flat floor stays level however you lean, a wall or
 * person is vertical, and furniture is a jump. Only the slope is used, not absolute
 * heights, so the sensor height doesn't matter and a few degrees of mount error
 * only tilts the line by that much. Pure logic, no Android.
 */
class StairDetector(private val pitchOffsetDeg: Double = FORWARD_PITCH_DEG) {

    private var streak = 0

    /** Latest frame's analysis (debug view). */
    var last: StairAnalysis? = null
        private set

    /** Feed each new profile; true once stairs are seen in [CONFIRM_FRAMES] frames in a row. */
    fun update(profile: ForwardProfile): Boolean {
        val a = analyze(profile, pitchOffsetDeg)
        last = a
        streak = if (a.stairsUp) streak + 1 else 0
        return streak >= CONFIRM_FRAMES
    }

    fun reset() {
        streak = 0
        last = null
    }

    companion object {
        /** VL53L5CX: 45 deg vertical field, 8 rows. */
        const val FOV_DEG = 45.0
        /**
         * Forward sensor's tilt below horizontal when standing straight. Assumed level;
         * an error of a few degrees only tilts the fitted slope by the same amount.
         */
        const val FORWARD_PITCH_DEG = 0.0
        /** Rows looking higher than this are left out (ceiling, far walls). */
        const val MAX_ELEVATION_DEG = 9.0
        const val MIN_POINTS = 3
        /** The points must cover at least this much ground (a wall covers ~none). */
        const val MIN_SPAN_MM = 300.0
        const val MIN_SLOPE_DEG = 20.0
        const val MAX_SLOPE_DEG = 50.0
        /** Steps make the points zig-zag a little; furniture or a corner makes a jump. */
        const val MAX_RMS_MM = 120.0
        /** ~200 ms at 15 Hz. */
        const val CONFIRM_FRAMES = 3

        /** Row [row]'s center, degrees above (+) / below (-) the sensor's axis; row 0 = top. */
        fun rowElevationDeg(row: Int): Double = FOV_DEG / 2 - FOV_DEG / ForwardProfile.ROWS * (row + 0.5)

        fun analyze(p: ForwardProfile, pitchOffsetDeg: Double = FORWARD_PITCH_DEG): StairAnalysis {
            if (!p.leanValid) return StairAnalysis(0, null, null, false)

            // The surface nearest the feet: from the lowest valid row upward, until a gap.
            val usable = (ForwardProfile.ROWS - 1 downTo 0).filter { rowElevationDeg(it) <= MAX_ELEVATION_DEG }
            val start = usable.indexOfFirst { p.rowsMm[it] > 0 }
            if (start < 0) return StairAnalysis(0, null, null, false)
            val rows = usable.drop(start).takeWhile { p.rowsMm[it] > 0 }

            val xs = DoubleArray(rows.size)
            val zs = DoubleArray(rows.size)
            rows.forEachIndexed { i, row ->
                val down = Math.toRadians(-rowElevationDeg(row) + p.leanDeg + pitchOffsetDeg)
                val d = p.rowsMm[row].toDouble()
                xs[i] = d * cos(down)  // ahead
                zs[i] = -d * sin(down) // height relative to the sensor
            }
            val n = rows.size
            if (n < MIN_POINTS || xs.max() - xs.min() < MIN_SPAN_MM) return StairAnalysis(n, null, null, false)

            // Least squares z = a + b x.
            val mx = xs.average()
            val mz = zs.average()
            var sxx = 0.0
            var sxz = 0.0
            for (i in 0 until n) {
                sxx += (xs[i] - mx) * (xs[i] - mx)
                sxz += (xs[i] - mx) * (zs[i] - mz)
            }
            val b = sxz / sxx
            val a = mz - b * mx
            var sse = 0.0
            for (i in 0 until n) {
                val r = zs[i] - (a + b * xs[i])
                sse += r * r
            }
            val rms = sqrt(sse / n)
            val slope = Math.toDegrees(atan(b))
            val stairs = slope in MIN_SLOPE_DEG..MAX_SLOPE_DEG && rms <= MAX_RMS_MM
            return StairAnalysis(n, slope, rms, stairs)
        }
    }
}
