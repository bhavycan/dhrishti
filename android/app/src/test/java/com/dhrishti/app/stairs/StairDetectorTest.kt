package com.dhrishti.app.stairs

import com.dhrishti.app.ble.ForwardProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.tan

class StairDetectorTest {

    // ------------------------------------------------------------------ simulated scenes

    /** Height of the surface (mm above the floor you stand on) at [x] mm ahead. */
    private fun interface Scene {
        fun heightAt(x: Double): Double
    }

    private val flatFloor = Scene { 0.0 }

    /** Stairs going up: first riser [startMm] ahead, 170 mm risers, 280 mm treads. */
    private fun stairsUp(startMm: Double, riser: Double = 170.0, tread: Double = 280.0) = Scene { x ->
        if (x < startMm) 0.0 else (floor((x - startMm) / tread) + 1) * riser
    }

    private fun wall(atMm: Double) = Scene { x -> if (x < atMm) 0.0 else 10_000.0 }

    private fun box(atMm: Double, depthMm: Double, heightMm: Double) =
        Scene { x -> if (x in atMm..atMm + depthMm) heightMm else 0.0 }

    /** The floor drops by [dropMm] from [atMm] on (top of stairs going down / a ledge). */
    private fun drop(atMm: Double, dropMm: Double) = Scene { x -> if (x < atMm) 0.0 else -dropMm }

    private fun ramp(startMm: Double, slopeDeg: Double) =
        Scene { x -> if (x < startMm) 0.0 else (x - startMm) * tan(Math.toRadians(slopeDeg)) }

    /**
     * What the unit would send: for each row, march along its ray (row angle + lean)
     * from a sensor [sensorHeightMm] above the floor until it meets the scene.
     * 0 = beyond [rangeMm] (no valid zone).
     */
    private fun profile(
        scene: Scene,
        leanDeg: Double = 0.0,
        sensorHeightMm: Double = 1300.0,
        rangeMm: Double = 4000.0,
        leanValid: Boolean = true,
    ): ForwardProfile {
        val rows = IntArray(8) { row ->
            val down = Math.toRadians(-StairDetector.rowElevationDeg(row) + leanDeg) // below horizontal
            var d = 0.0
            var hit = 0
            while (d <= rangeMm) {
                val x = d * cos(down)
                val z = sensorHeightMm - d * sin(down) // height above the floor
                if (z <= scene.heightAt(x)) {
                    hit = hypot(x, sensorHeightMm - z).toInt()
                    break
                }
                d += 5.0
            }
            hit
        }
        return ForwardProfile(leanValid = leanValid, leanDeg = leanDeg.toFloat(), rowsMm = rows)
    }

    private fun isStairs(p: ForwardProfile) = StairDetector.analyze(p).stairsUp

    // ------------------------------------------------------------------ geometry

    @Test
    fun rowAnglesCoverTheFortyFiveDegreeFieldTopFirst() {
        assertEquals(19.6875, StairDetector.rowElevationDeg(0), 1e-9)
        assertEquals(2.8125, StairDetector.rowElevationDeg(3), 1e-9)
        assertEquals(-19.6875, StairDetector.rowElevationDeg(7), 1e-9)
    }

    // ------------------------------------------------------------------ stairs up

    @Test
    fun stairsOneMeterAheadAreStairs() {
        val a = StairDetector.analyze(profile(stairsUp(1000.0)))
        assertTrue("slope ${a.slopeDeg}, rms ${a.rmsMm}, points ${a.points}", a.stairsUp)
    }

    @Test
    fun stairsAtSeveralDistancesAreStairs() {
        for (start in listOf(300.0, 600.0, 1500.0, 2000.0)) {
            val a = StairDetector.analyze(profile(stairsUp(start)))
            assertTrue("start $start: slope ${a.slopeDeg}, rms ${a.rmsMm}, points ${a.points}", a.stairsUp)
        }
    }

    @Test
    fun stairsWhileLeaningAreStillStairs() {
        for (lean in listOf(-5.0, 8.0)) {
            val a = StairDetector.analyze(profile(stairsUp(1000.0), leanDeg = lean))
            assertTrue("lean $lean: slope ${a.slopeDeg}, rms ${a.rmsMm}, points ${a.points}", a.stairsUp)
        }
    }

    @Test
    fun steepStairsAreStairs() {
        assertTrue(isStairs(profile(stairsUp(1000.0, riser = 190.0, tread = 240.0))))
    }

    // ------------------------------------------------------------------ not stairs

    @Test
    fun flatFloorIsNotStairsEvenWhenLeaningForward() {
        for (lean in listOf(0.0, 10.0, 15.0)) {
            assertFalse("lean $lean", isStairs(profile(flatFloor, leanDeg = lean)))
        }
    }

    @Test
    fun wallOrPersonIsNotStairs() {
        for (at in listOf(500.0, 1200.0, 2500.0)) assertFalse("wall at $at", isStairs(profile(wall(at))))
    }

    @Test
    fun lowWallOrFurnitureIsNotStairs() {
        assertFalse(isStairs(profile(box(2000.0, 400.0, 1000.0))))
        assertFalse(isStairs(profile(box(3000.0, 500.0, 450.0))))
    }

    @Test
    fun stairsGoingDownAreNotStairsUp() {
        assertFalse(isStairs(profile(drop(1500.0, 1000.0))))
    }

    @Test
    fun gentleRampIsNotStairs() {
        assertFalse(isStairs(profile(ramp(1000.0, 8.0))))
    }

    @Test
    fun noLeanMeansNoDecision() {
        assertFalse(isStairs(profile(stairsUp(1000.0), leanValid = false)))
    }

    @Test
    fun nothingInRangeIsNotStairs() {
        assertFalse(isStairs(ForwardProfile(leanValid = true, leanDeg = 0f, rowsMm = IntArray(8))))
    }

    // ------------------------------------------------------------------ debounce

    @Test
    fun needsThreeFramesInARow() {
        val d = StairDetector()
        val stairs = profile(stairsUp(1000.0))
        assertFalse(d.update(stairs))
        assertFalse(d.update(stairs))
        assertTrue(d.update(stairs))
        assertTrue(d.update(stairs))
    }

    @Test
    fun oneNonStairsFrameRestartsTheCount() {
        val d = StairDetector()
        val stairs = profile(stairsUp(1000.0))
        d.update(stairs)
        d.update(stairs)
        assertFalse(d.update(profile(flatFloor)))
        assertFalse(d.update(stairs))
        assertFalse(d.update(stairs))
        assertTrue(d.update(stairs))
    }

    @Test
    fun resetForgetsTheCount() {
        val d = StairDetector()
        val stairs = profile(stairsUp(1000.0))
        d.update(stairs)
        d.update(stairs)
        d.reset()
        assertFalse(d.update(stairs))
    }
}
